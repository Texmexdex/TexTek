package com.textek.detector;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

public final class DriveService extends Service {
    static final String ACTION_START = "com.textek.detector.START_DRIVE";
    static final String ACTION_STOP = "com.textek.detector.STOP_DRIVE";
    private static final String ACTION_USB_PERMISSION = "com.textek.detector.USB_PERMISSION";
    private static final String STATUS_CHANNEL = "drive_status";
    private static final String DETECTION_CHANNEL = "detections";
    private static final String CAMERA_ALERT_CHANNEL = "camera_alerts";
    private static final int STATUS_NOTIFICATION_ID = 41;

    private final DriveBinder binder = new DriveBinder();
    private final Object stateLock = new Object();
    private final ExecutorService usbExecutor = Executors.newSingleThreadExecutor();
    private final AtomicInteger usbGeneration = new AtomicInteger();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private UsbManager usbManager;
    private LocationManager locationManager;
    private DetectorDatabase database;
    private CameraCache cameraCache;
    private ProximityMonitor proximityMonitor;
    private volatile UsbCdcPort usbPort;
    private volatile boolean running;
    private boolean permissionPending;
    private boolean usbConnecting;
    private long sessionId = -1;
    private Location freshestLocation;
    private String usbState = "Stopped";
    private float gpsAccuracy = -1f;
    private long detectionCount;
    private long uniqueCount;
    private int channel;
    private long droppedCount;
    private String lastCandidate = "No detections yet";
    private final ArrayList<String> recent = new ArrayList<>();
    private final Set<String> seenCandidates = new HashSet<>();
    private int cameraCount;
    private double nearestCameraDistance = -1;
    private float nearestCameraBearing;

    public static final class Snapshot {
        public final boolean running;
        public final long sessionId;
        public final String usbState;
        public final float gpsAccuracy;
        public final long detections;
        public final long unique;
        public final int channel;
        public final long dropped;
        public final String lastCandidate;
        public final ArrayList<String> recent;
        public final int cameraCount;
        public final double nearestCameraDistance;
        public final float nearestCameraBearing;

        Snapshot(boolean running, long sessionId, String usbState, float gpsAccuracy,
                 long detections, long unique, int channel, long dropped,
                 String lastCandidate, ArrayList<String> recent,
                 int cameraCount, double nearestCameraDistance, float nearestCameraBearing) {
            this.running = running;
            this.sessionId = sessionId;
            this.usbState = usbState;
            this.gpsAccuracy = gpsAccuracy;
            this.detections = detections;
            this.unique = unique;
            this.channel = channel;
            this.dropped = dropped;
            this.lastCandidate = lastCandidate;
            this.recent = recent;
            this.cameraCount = cameraCount;
            this.nearestCameraDistance = nearestCameraDistance;
            this.nearestCameraBearing = nearestCameraBearing;
        }
    }

    public final class DriveBinder extends Binder {
        public Snapshot getSnapshot() { return snapshot(); }
        public long getSessionId() { return sessionId; }
        public boolean isRunning() { return running; }
        public void requestStatus() {
            UsbCdcPort port = usbPort;
            if (port != null) usbExecutor.execute(() -> port.writeLine("STATUS"));
        }
    }

    private final LocationListener locationListener = new LocationListener() {
        @Override public void onLocationChanged(Location location) { acceptLocation(location); }
        @Override public void onProviderEnabled(String provider) { }
        @Override public void onProviderDisabled(String provider) { }
        @Override public void onStatusChanged(String provider, int status, Bundle extras) { }
    };

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (ACTION_USB_PERMISSION.equals(action)) {
                permissionPending = false;
                if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                        && isTarget(device)) {
                    startForegroundSafely();
                    connectDevice(device);
                } else {
                    setUsbState("USB permission denied");
                }
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action) && isTarget(device)) {
                ensureUsb();
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action) && isTarget(device)) {
                closeUsb();
                setUsbState("Detector detached");
            }
        }
    };

    @SuppressLint("UnspecifiedRegisterReceiverFlag") // Pre-33 overload has no export flag.
    @Override
    public void onCreate() {
        super.onCreate();
        usbManager = (UsbManager) getSystemService(USB_SERVICE);
        locationManager = (LocationManager) getSystemService(LOCATION_SERVICE);
        database = new DetectorDatabase(this);
        cameraCache = new CameraCache(this);
        proximityMonitor = new ProximityMonitor();
        createNotificationChannels();
        IntentFilter filter = new IntentFilter(ACTION_USB_PERMISSION);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbReceiver, filter, RECEIVER_NOT_EXPORTED);
        else registerReceiver(usbReceiver, filter);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            shutdownDrive();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!running) startDrive();
        return START_STICKY;
    }

    @Override public IBinder onBind(Intent intent) { return binder; }

    private void startDrive() {
        running = true;
        sessionId = database.startSession();
        synchronized (stateLock) {
            detectionCount = 0;
            uniqueCount = 0;
            channel = 0;
            droppedCount = 0;
            gpsAccuracy = -1f;
            lastCandidate = "No detections yet";
            recent.clear();
            seenCandidates.clear();
        }
        if (!startForegroundSafely()) {
            running = false;
            database.endSession(sessionId);
            stopSelf();
            return;
        }
        startLocationUpdates();
        ensureUsb();
    }

    private boolean startForegroundSafely() {
        Notification notification = buildStatusNotification();
        if (Build.VERSION.SDK_INT >= 29) {
            int types = 0;
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED) {
                types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
            }
            if (hasTargetUsbPermission()) {
                types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
            }
            // Allow starting with just location (database-only mode)
            if (types == 0) return false;
            startForeground(STATUS_NOTIFICATION_ID, notification, types);
        } else {
            startForeground(STATUS_NOTIFICATION_ID, notification);
        }
        return true;
    }

    private boolean hasTargetUsbPermission() {
        for (UsbDevice device : usbManager.getDeviceList().values()) {
            if (isTarget(device) && usbManager.hasPermission(device)) return true;
        }
        return false;
    }

    private void startLocationUpdates() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) return;
        requestProvider(LocationManager.GPS_PROVIDER);
        requestProvider(LocationManager.NETWORK_PROVIDER);
    }

    private void requestProvider(String provider) {
        try {
            if (locationManager.getAllProviders().contains(provider)) {
                locationManager.requestLocationUpdates(provider, 1000L, 0f,
                        locationListener, Looper.getMainLooper());
            }
        } catch (SecurityException ignored) { }
    }

    private void acceptLocation(Location location) {
        if (!running || location == null) return;
        synchronized (stateLock) {
            if (freshestLocation != null && location.getElapsedRealtimeNanos()
                    < freshestLocation.getElapsedRealtimeNanos()) return;
            freshestLocation = new Location(location);
            gpsAccuracy = location.hasAccuracy() ? location.getAccuracy() : -1f;
        }
        database.insertTrackPoint(sessionId, location);
        evaluateProximity(location);
        notifyStatus();
    }

    private void evaluateProximity(Location location) {
        try {
            List<Camera> nearby = cameraCache.getNearby(
                    location.getLatitude(), location.getLongitude(), 1500);
            synchronized (stateLock) {
                cameraCount = cameraCache.getCount();
            }
            if (nearby.isEmpty()) {
                synchronized (stateLock) {
                    nearestCameraDistance = -1;
                    nearestCameraBearing = 0;
                }
                return;
            }
            ProximityMonitor.ProximityResult result = proximityMonitor.evaluate(location, nearby);
            synchronized (stateLock) {
                if (result.nearestCamera != null) {
                    nearestCameraDistance = result.nearestDistance;
                    nearestCameraBearing = result.nearestBearing;
                } else {
                    nearestCameraDistance = -1;
                    nearestCameraBearing = 0;
                }
            }
            if (result.alertLevel != ProximityMonitor.AlertLevel.NONE) {
                postCameraAlertNotification(result);
            }
        } catch (Exception ignored) {
            // Camera proximity is best-effort; don't crash the drive
        }
    }

    private void postCameraAlertNotification(ProximityMonitor.ProximityResult result) {
        String title;
        switch (result.alertLevel) {
            case IMMINENT: title = "⚠️ ALPR camera IMMINENT — " + Math.round(result.nearestDistance) + "m"; break;
            case MEDIUM: title = "⚠️ ALPR camera nearby — " + Math.round(result.nearestDistance) + "m"; break;
            default: title = "ALPR camera ahead — " + Math.round(result.nearestDistance) + "m"; break;
        }
        String text = String.format(Locale.US, "Bearing %.0f° · %s",
                result.nearestBearing,
                result.nearestCamera != null && !result.nearestCamera.manufacturer.isEmpty()
                        ? result.nearestCamera.manufacturer : "Unknown manufacturer");
        PendingIntent open = PendingIntent.getActivity(this, 3,
                new Intent(this, MapActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification notification = new Notification.Builder(this, CAMERA_ALERT_CHANNEL)
                .setSmallIcon(com.textek.detector.R.drawable.ic_detector)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(open)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_ALARM)
                .build();
        try {
            getSystemService(NotificationManager.class).notify(
                    2000 + (int) (result.alertedCameraId % 10000), notification);
        } catch (SecurityException ignored) { }
    }

    private void ensureUsb() {
        if (!running || usbPort != null || usbConnecting || permissionPending) return;
        java.util.Collection<UsbDevice> devices = usbManager.getDeviceList().values();
        UsbDevice target = null;
        for (UsbDevice device : devices) {
            if (!isTarget(device)) continue;
            if (target == null || device.getProductId() == UsbCdcPort.PRODUCT_ID) target = device;
            if (device.getProductId() == UsbCdcPort.PRODUCT_ID) break;
        }
        if (target == null) {
            setUsbState(describeUsbDevices(devices));
            mainHandler.postDelayed(this::ensureUsb, 2000L);
            return;
        }
        final String identifier = UsbCdcPort.identifier(target);
        if (!usbManager.hasPermission(target)) {
            permissionPending = true;
            setUsbState("Allow USB access · " + identifier);
            int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) pendingFlags |= PendingIntent.FLAG_MUTABLE;
            PendingIntent permissionIntent = PendingIntent.getBroadcast(this, 0,
                    new Intent(ACTION_USB_PERMISSION).setPackage(getPackageName()), pendingFlags);
            usbManager.requestPermission(target, permissionIntent);
            return;
        }
        connectDevice(target);
    }

    private String describeUsbDevices(java.util.Collection<UsbDevice> devices) {
        if (devices.isEmpty()) return "No USB device · enable OTG/host";
        StringBuilder observed = new StringBuilder("Found ");
        int shown = 0;
        for (UsbDevice device : devices) {
            if (shown++ > 0) observed.append(", ");
            observed.append(UsbCdcPort.identifier(device));
            if (shown == 2) break;
        }
        if (devices.size() > shown) observed.append(" +").append(devices.size() - shown);
        return observed.append(" · not compatible").toString();
    }

    private void connectDevice(UsbDevice device) {
        if (!running || device == null || usbConnecting || usbPort != null) return;
        usbConnecting = true;
        int generation = usbGeneration.incrementAndGet();
        setUsbState("Opening CDC interface…");
        usbExecutor.execute(() -> {
            try {
                UsbCdcPort port = UsbCdcPort.open(usbManager, device);
                if (!running || generation != usbGeneration.get()) {
                    port.close();
                    return;
                }
                usbPort = port;
                usbConnecting = false;
                setUsbState("Connected · " + UsbCdcPort.identifier(device));
                port.writeLine("STATUS");
                port.readLoop(new UsbCdcPort.LineListener() {
                    @Override public void onLine(String line) {
                        if (generation == usbGeneration.get()) parseProtocolLine(line);
                    }
                    @Override public void onDisconnected(String reason) {
                        if (generation == usbGeneration.get()) handleUsbLoss(reason);
                    }
                });
            } catch (Exception error) {
                usbConnecting = false;
                if (generation == usbGeneration.get()) handleUsbLoss(error.getMessage());
            }
        });
    }

    private void parseProtocolLine(String line) {
        String text = line.trim();
        if (!text.startsWith("{") || !text.endsWith("}")) return;
        try {
            JSONObject event = new JSONObject(text);
            if (event.optInt("protocol", -1) != 1) return;
            String name = event.optString("event", "");
            if ("ready".equals(name)) {
                setUsbState(event.optBoolean("scanner_ready", false)
                        ? "Connected · scanner ready" : "Connected · scanner unavailable");
            } else if ("status".equals(name)) {
                synchronized (stateLock) {
                    detectionCount = event.optLong("detections", detectionCount);
                    uniqueCount = event.optLong("unique", uniqueCount);
                    channel = event.optInt("channel", channel);
                    droppedCount = event.optLong("dropped", droppedCount);
                }
                notifyStatus();
            } else if ("detection".equals(name)) {
                acceptDetection(event);
            }
        } catch (JSONException ignored) {
            // Boot logs and malformed/non-JSON serial lines are intentionally ignored.
        }
    }

    private void acceptDetection(JSONObject event) {
        String mac = event.optString("mac", "unknown");
        int rssi = event.optInt("rssi", 0);
        int eventChannel = event.optInt("channel", 0);
        String line = String.format(Locale.US, "%s  %d dBm  CH %d", mac, rssi, eventChannel);
        Location location;
        long ageMs = -1L;
        synchronized (stateLock) {
            detectionCount++;
            seenCandidates.add(mac);
            uniqueCount = Math.max(uniqueCount, seenCandidates.size());
            channel = eventChannel;
            lastCandidate = line;
            recent.add(0, line);
            while (recent.size() > 8) recent.remove(recent.size() - 1);
            location = freshestLocation == null ? null : new Location(freshestLocation);
            if (location != null) {
                ageMs = Math.max(0L, (SystemClock.elapsedRealtimeNanos()
                        - location.getElapsedRealtimeNanos()) / 1_000_000L);
            }
        }
        database.insertDetection(sessionId, event, location, ageMs);
        postDetectionNotification(mac, rssi, eventChannel);
        notifyStatus();
    }

    private void handleUsbLoss(String reason) {
        closeUsb();
        setUsbState("Disconnected" + (reason == null ? "" : " · " + reason));
        if (running) mainHandler.postDelayed(this::ensureUsb, 2000L);
    }

    private void closeUsb() {
        usbGeneration.incrementAndGet();
        usbConnecting = false;
        permissionPending = false;
        UsbCdcPort port = usbPort;
        usbPort = null;
        if (port != null) port.close();
    }

    private boolean isTarget(UsbDevice device) {
        return UsbCdcPort.isCompatible(device);
    }

    private void setUsbState(String value) {
        synchronized (stateLock) { usbState = value; }
        notifyStatus();
    }

    private Snapshot snapshot() {
        synchronized (stateLock) {
            return new Snapshot(running, sessionId, usbState, gpsAccuracy,
                    detectionCount, uniqueCount, channel, droppedCount,
                    lastCandidate, new ArrayList<>(recent),
                    cameraCount, nearestCameraDistance, nearestCameraBearing);
        }
    }

    private void createNotificationChannels() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        NotificationChannel status = new NotificationChannel(STATUS_CHANNEL,
                "Drive status", NotificationManager.IMPORTANCE_LOW);
        status.setDescription("Persistent detector, USB, and GPS status");
        status.setShowBadge(false);
        manager.createNotificationChannel(status);

        NotificationChannel detections = new NotificationChannel(DETECTION_CHANNEL,
                "Detector alerts", NotificationManager.IMPORTANCE_HIGH);
        detections.setDescription("Sound and vibration when a candidate is detected");
        detections.enableVibration(true);
        detections.setVibrationPattern(new long[]{0, 180, 100, 260});
        manager.createNotificationChannel(detections);

        NotificationChannel cameraAlerts = new NotificationChannel(CAMERA_ALERT_CHANNEL,
                "ALPR camera alerts", NotificationManager.IMPORTANCE_HIGH);
        cameraAlerts.setDescription("Sound and vibration when approaching an ALPR camera");
        cameraAlerts.enableVibration(true);
        cameraAlerts.setVibrationPattern(new long[]{0, 300, 150, 300});
        manager.createNotificationChannel(cameraAlerts);
    }

    private Notification buildStatusNotification() {
        Snapshot state = snapshot();
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent content = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, DriveService.class).setAction(ACTION_STOP);
        PendingIntent stopIntent = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        String gps = state.gpsAccuracy >= 0
                ? String.format(Locale.US, "GPS ±%.0f m", state.gpsAccuracy) : "GPS waiting";
        return new Notification.Builder(this, STATUS_CHANNEL)
                .setSmallIcon(com.textek.detector.R.drawable.ic_detector)
                .setContentTitle("TexTek drive active")
                .setContentText(state.usbState + " · " + gps)
                .setContentIntent(content)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .addAction(new Notification.Action.Builder(null, "Stop", stopIntent).build())
                .build();
    }

    private void notifyStatus() {
        if (!running) return;
        try {
            getSystemService(NotificationManager.class).notify(
                    STATUS_NOTIFICATION_ID, buildStatusNotification());
        } catch (SecurityException ignored) { }
    }

    private void postDetectionNotification(String mac, int rssi, int detectorChannel) {
        PendingIntent open = PendingIntent.getActivity(this, 2,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification notification = new Notification.Builder(this, DETECTION_CHANNEL)
                .setSmallIcon(com.textek.detector.R.drawable.ic_detector)
                .setContentTitle("Candidate detected")
                .setContentText(String.format(Locale.US, "%s · %d dBm · channel %d",
                        mac, rssi, detectorChannel))
                .setContentIntent(open)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_ALARM)
                .build();
        try {
            getSystemService(NotificationManager.class).notify(
                    1000 + (int) (System.currentTimeMillis() % 100000), notification);
        } catch (SecurityException ignored) { }
    }

    private void shutdownDrive() {
        if (!running) return;
        running = false;
        mainHandler.removeCallbacksAndMessages(null);
        try { locationManager.removeUpdates(locationListener); } catch (SecurityException ignored) { }
        closeUsb();
        database.endSession(sessionId);
        synchronized (stateLock) {
            usbState = "Stopped";
            freshestLocation = null;
            gpsAccuracy = -1f;
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
    }

    @Override
    public void onDestroy() {
        shutdownDrive();
        try { unregisterReceiver(usbReceiver); } catch (IllegalArgumentException ignored) { }
        usbExecutor.shutdownNow();
        database.close();
        cameraCache.close();
        super.onDestroy();
    }
}
