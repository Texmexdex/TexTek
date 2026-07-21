package com.textek.detector;

import android.Manifest;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final int REQUEST_PERMISSIONS = 80;
    private static final int BG = Color.rgb(9, 14, 20);
    private static final int SURFACE = Color.rgb(18, 27, 37);
    private static final int ACCENT = Color.rgb(56, 230, 176);
    private static final int TEXT = Color.rgb(244, 248, 251);
    private static final int MUTED = Color.rgb(145, 163, 181);

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService exportExecutor = Executors.newSingleThreadExecutor();
    private DriveService.DriveBinder service;
    private boolean bound;
    private TextView statusBanner;
    private TextView usbValue;
    private TextView gpsValue;
    private TextView detectionsValue;
    private TextView uniqueValue;
    private TextView channelValue;
    private TextView droppedValue;
    private TextView lastCandidate;
    private TextView cameraValue;
    private LinearLayout recentList;

    private final Runnable poller = new Runnable() {
        @Override public void run() {
            renderSnapshot();
            handler.postDelayed(this, 500L);
        }
    };

    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            service = (DriveService.DriveBinder) binder;
            bound = true;
            renderSnapshot();
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            bound = false;
            service = null;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        setContentView(buildDashboard());
    }

    @Override
    protected void onStart() {
        super.onStart();
        bindService(new Intent(this, DriveService.class), connection, Context.BIND_AUTO_CREATE);
        handler.post(poller);
    }

    @Override
    protected void onStop() {
        handler.removeCallbacks(poller);
        if (bound) unbindService(connection);
        bound = false;
        service = null;
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        exportExecutor.shutdownNow();
        super.onDestroy();
    }

    private View buildDashboard() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(BG);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(18), dp(18), dp(28));
        scroll.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView eyebrow = text("TEXTEK  /  DRIVE CONSOLE", 12, ACCENT, Typeface.BOLD);
        eyebrow.setLetterSpacing(0.12f);
        root.addView(eyebrow);
        TextView title = text("Detector dashboard", 30, TEXT, Typeface.BOLD);
        root.addView(title, margins(-2, 4, 0, 4));
        TextView intro = text("USB CDC telemetry with live route tagging", 14, MUTED, Typeface.NORMAL);
        root.addView(intro, margins(0, 0, 0, 18));

        statusBanner = text("DRIVE SERVICE STOPPED", 13, MUTED, Typeface.BOLD);
        statusBanner.setGravity(Gravity.CENTER_VERTICAL);
        statusBanner.setPadding(dp(14), 0, dp(14), 0);
        statusBanner.setBackground(roundRect(SURFACE, 14, Color.rgb(37, 51, 65)));
        root.addView(statusBanner, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(50)));

        LinearLayout primary = row();
        root.addView(primary, margins(0, 12, 0, 0));
        usbValue = addMetric(primary, "USB LINK", "Stopped");
        gpsValue = addMetric(primary, "GPS ACCURACY", "Waiting");

        LinearLayout counts = row();
        root.addView(counts, margins(0, 10, 0, 0));
        detectionsValue = addMetric(counts, "DETECTIONS", "0");
        uniqueValue = addMetric(counts, "UNIQUE", "0");

        LinearLayout radio = row();
        root.addView(radio, margins(0, 10, 0, 0));
        channelValue = addMetric(radio, "CHANNEL", "—");
        droppedValue = addMetric(radio, "DROPPED", "0");

        LinearLayout cameraRow = row();
        root.addView(cameraRow, margins(0, 10, 0, 0));
        cameraValue = addMetric(cameraRow, "NEAREST CAMERA", "—");

        LinearLayout candidateCard = card();
        root.addView(candidateCard, margins(0, 10, 0, 0));
        candidateCard.addView(text("LAST CANDIDATE", 11, MUTED, Typeface.BOLD));
        lastCandidate = text("No detections yet", 17, TEXT, Typeface.BOLD);
        lastCandidate.setPadding(0, dp(8), 0, 0);
        candidateCard.addView(lastCandidate);

        LinearLayout controls = row();
        root.addView(controls, margins(0, 14, 0, 0));
        controls.addView(button("START", ACCENT, BG, view -> requestAndStart()), weightMargin(1f, 0, 0, 5));
        controls.addView(button("STOP", Color.rgb(44, 58, 72), TEXT, view -> stopDrive()), weightMargin(1f, 0, 5, 0));

        LinearLayout tools = row();
        root.addView(tools, margins(0, 8, 0, 0));
        tools.addView(button("STATUS", Color.rgb(28, 42, 55), TEXT, view -> requestStatus()), weightMargin(1f, 0, 0, 5));
        tools.addView(button("EXPORT", Color.rgb(28, 42, 55), ACCENT, view -> exportSession()), weightMargin(1f, 0, 5, 0));

        LinearLayout mapRow = row();
        root.addView(mapRow, margins(0, 8, 0, 0));
        mapRow.addView(button("MAP", Color.rgb(28, 55, 42), ACCENT, view -> openMap()), weightMargin(1f, 0, 0, 0));

        LinearLayout recentCard = card();
        root.addView(recentCard, margins(0, 14, 0, 0));
        TextView recentTitle = text("RECENT DETECTIONS", 11, MUTED, Typeface.BOLD);
        recentTitle.setPadding(0, 0, 0, dp(8));
        recentCard.addView(recentTitle);
        recentList = new LinearLayout(this);
        recentList.setOrientation(LinearLayout.VERTICAL);
        recentCard.addView(recentList);
        renderRecent(new ArrayList<>());
        return scroll;
    }

    private void requestAndStart() {
        List<String> missing = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!missing.isEmpty()) {
            requestPermissions(missing.toArray(new String[0]), REQUEST_PERMISSIONS);
        } else {
            startDrive();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == REQUEST_PERMISSIONS) {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                    != PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, "Precise location is required to record telemetry",
                        Toast.LENGTH_LONG).show();
                return;
            }
            startDrive();
        }
    }

    private void startDrive() {
        Intent intent = new Intent(this, DriveService.class).setAction(DriveService.ACTION_START);
        startForegroundService(intent);
        Toast.makeText(this, "Drive service starting", Toast.LENGTH_SHORT).show();
    }

    private void stopDrive() {
        Intent intent = new Intent(this, DriveService.class).setAction(DriveService.ACTION_STOP);
        startService(intent);
    }

    private void requestStatus() {
        if (bound && service != null && service.isRunning()) {
            service.requestStatus();
            Toast.makeText(this, "STATUS sent", Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(this, "Start a drive first", Toast.LENGTH_SHORT).show();
        }
    }

    private void exportSession() {
        final long session = bound && service != null ? service.getSessionId() : -1L;
        Toast.makeText(this, "Preparing GeoJSON…", Toast.LENGTH_SHORT).show();
        exportExecutor.execute(() -> {
            try {
                GeoJsonExporter.Result result = GeoJsonExporter.export(this, session);
                runOnUiThread(() -> shareExport(result));
            } catch (Exception error) {
                runOnUiThread(() -> Toast.makeText(this,
                        "Export failed: " + error.getMessage(), Toast.LENGTH_LONG).show());
            }
        });
    }

    private void shareExport(GeoJsonExporter.Result result) {
        Intent share = new Intent(Intent.ACTION_SEND);
        share.setType("application/geo+json");
        share.putExtra(Intent.EXTRA_STREAM, result.uri);
        share.putExtra(Intent.EXTRA_SUBJECT, "TexTek drive session " + result.sessionId);
        share.setClipData(android.content.ClipData.newRawUri("GeoJSON route", result.uri));
        share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(share, "Share GeoJSON"));
    }

    private void openMap() {
        startActivity(new Intent(this, MapActivity.class));
    }

    private void renderSnapshot() {
        if (!bound || service == null) return;
        DriveService.Snapshot snapshot = service.getSnapshot();
        statusBanner.setText(snapshot.running ? "●  DRIVE SERVICE ACTIVE" : "DRIVE SERVICE STOPPED");
        statusBanner.setTextColor(snapshot.running ? ACCENT : MUTED);
        usbValue.setText(snapshot.usbState);
        gpsValue.setText(snapshot.gpsAccuracy >= 0
                ? String.format(java.util.Locale.US, "±%.0f m", snapshot.gpsAccuracy) : "Waiting");
        detectionsValue.setText(String.format(java.util.Locale.getDefault(),
                "%,d", snapshot.detections));
        uniqueValue.setText(String.format(java.util.Locale.getDefault(),
                "%,d", snapshot.unique));
        channelValue.setText(snapshot.channel > 0 ? Integer.toString(snapshot.channel) : "—");
        droppedValue.setText(String.format(java.util.Locale.getDefault(),
                "%,d", snapshot.dropped));
        lastCandidate.setText(snapshot.lastCandidate);
        if (snapshot.nearestCameraDistance >= 0) {
            cameraValue.setText(String.format(java.util.Locale.US, "%.0f m · %.0f°",
                    snapshot.nearestCameraDistance, snapshot.nearestCameraBearing));
        } else {
            cameraValue.setText(snapshot.cameraCount > 0
                    ? snapshot.cameraCount + " cached" : "—");
        }
        renderRecent(snapshot.recent);
    }

    private void renderRecent(List<String> rows) {
        recentList.removeAllViews();
        if (rows.isEmpty()) {
            recentList.addView(text("Candidates will appear here as you drive.", 14, MUTED, Typeface.NORMAL));
            return;
        }
        for (int i = 0; i < rows.size(); i++) {
            TextView item = text(rows.get(i), 14, i == 0 ? TEXT : MUTED, Typeface.NORMAL);
            item.setPadding(0, dp(9), 0, dp(9));
            if (i < rows.size() - 1) item.setBackgroundColor(Color.rgb(25, 36, 48));
            recentList.addView(item, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        return row;
    }

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(15), dp(14), dp(15), dp(14));
        card.setBackground(roundRect(SURFACE, 14, 0));
        return card;
    }

    private TextView addMetric(LinearLayout row, String label, String initial) {
        LinearLayout card = card();
        card.addView(text(label, 11, MUTED, Typeface.BOLD));
        TextView value = text(initial, 18, TEXT, Typeface.BOLD);
        value.setMaxLines(2);
        value.setPadding(0, dp(7), 0, 0);
        card.addView(value);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        if (row.getChildCount() == 0) params.setMargins(0, 0, dp(5), 0);
        else params.setMargins(dp(5), 0, 0, 0);
        row.addView(card, params);
        return value;
    }

    private Button button(String label, int background, int foreground, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(label);
        button.setTextSize(13);
        button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        button.setTextColor(foreground);
        button.setAllCaps(false);
        button.setGravity(Gravity.CENTER);
        button.setPadding(dp(8), 0, dp(8), 0);
        button.setBackground(roundRect(background, 12, 0));
        button.setOnClickListener(listener);
        return button;
    }

    private TextView text(String value, int sp, int color, int style) {
        TextView text = new TextView(this);
        text.setText(value);
        text.setTextSize(sp);
        text.setTextColor(color);
        text.setTypeface(Typeface.create("sans", style));
        return text;
    }

    private GradientDrawable roundRect(int fill, int radiusDp, int stroke) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(dp(radiusDp));
        if (stroke != 0) drawable.setStroke(dp(1), stroke);
        return drawable;
    }

    private LinearLayout.LayoutParams margins(int left, int top, int right, int bottom) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMargins(dp(left), dp(top), dp(right), dp(bottom));
        return params;
    }

    private LinearLayout.LayoutParams weightMargin(float weight, int top, int left, int right) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp(50), weight);
        params.setMargins(dp(left), dp(top), dp(right), 0);
        return params;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
