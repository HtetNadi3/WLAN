package com.howling.radar;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.GeomagneticField;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.location.LocationManager;
import android.location.Location;
import android.view.View;
import android.view.WindowManager;
import android.view.Surface;
import android.widget.Toast;

public class MainActivity extends Activity implements SensorEventListener {
    private RadarView radarView;
    private SensorManager sensorManager;
    private WifiManager wifiManager;
    private float[] gravity = new float[3];
    private float[] geomagnetic = new float[3];
    private float currentAzimuth = 0;
    private boolean hasRotationVector = false;
    private float declinationDeg = 0f;
    private long lastDeclinationUpdateMs = 0L;
    private static final long DECLINATION_UPDATE_INTERVAL_MS = 6L * 60L * 60L * 1000L; // 6 hours

    private final Handler scanHandler = new Handler(Looper.getMainLooper());
    private static final int SCAN_INTERVAL = 10000;
    private static final int REQ_PERMISSIONS = 2001;
    private boolean receiverRegistered = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        
        // --- အရေးကြီးဆုံးအပိုင်း- Database ကို Load လုပ်ခြင်း ---
        MacVendorHelper.loadDatabase(this);

        // Full Screen Code
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);
        hideSystemUI();
        
        setContentView(R.layout.activity_main);

        radarView = findViewById(R.id.radarView);
        sensorManager = (SensorManager) getSystemService(SENSOR_SERVICE);
        wifiManager = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);

        if (!hasWifiPermission() || !hasLocationPermission()) {
            requestAllPermissions();
        }
        // Scanning/registerReceiver ကို onResume() မှာပဲ စမယ်
    }

    private boolean hasWifiPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            return checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED;
        } else {
            return hasLocationPermission();
        }
    }

    private boolean hasLocationPermission() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestAllPermissions() {
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{
                    Manifest.permission.NEARBY_WIFI_DEVICES,
                    Manifest.permission.ACCESS_FINE_LOCATION
            }, REQ_PERMISSIONS);
        } else {
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_PERMISSIONS);
        }
    }

    private void hideSystemUI() {
        View decorView = getWindow().getDecorView();
        decorView.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN);
    }

    private final BroadcastReceiver wifiReceiver = new BroadcastReceiver() {
        @Override
        @SuppressLint("MissingPermission")
        public void onReceive(Context context, Intent intent) {
            // success=false ဖြစ်တတ်ပေမယ့် cached results ရှိနိုင်တာကြောင့် အမြဲ update လုပ်မယ်
            radarView.updateBlips(wifiManager.getScanResults());
        }
    };

    private void startScanning() {
        // Cached results ကို အမြန်ပြသပြီး ပထမ scan ကို ချက်ချင်းစခိုင်းမယ်
        try { radarView.updateBlips(wifiManager.getScanResults()); } catch (Exception ignored) {}
        try { wifiManager.startScan(); } catch (Exception ignored) {}
        scanHandler.postDelayed(scanRunnable, SCAN_INTERVAL);
    }

    private void stopScanning() {
        scanHandler.removeCallbacks(scanRunnable);
    }

    private void registerWifiReceiver() {
        if (!receiverRegistered) {
            IntentFilter filter = new IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(wifiReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(wifiReceiver, filter);
            }
            receiverRegistered = true;
        }
    }

    private void unregisterWifiReceiver() {
        if (receiverRegistered) {
            try { unregisterReceiver(wifiReceiver); } catch (Exception ignored) {}
            receiverRegistered = false;
        }
    }

    private final Runnable scanRunnable = new Runnable() {
        @Override
        public void run() {
            // Cached results ကို ပုံမှန် refresh လုပ်မယ်
            try { radarView.updateBlips(wifiManager.getScanResults()); } catch (Exception ignored) {}
            if (hasWifiPermission()) {
                try { wifiManager.startScan(); } catch (Exception ignored) {}
            }
            scanHandler.postDelayed(this, SCAN_INTERVAL);
        }
    };

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode == REQ_PERMISSIONS) {
            boolean wifiOk = hasWifiPermission();
            boolean locOk = hasLocationPermission();
            if (wifiOk) {
                registerWifiReceiver();
                try { radarView.updateBlips(wifiManager.getScanResults()); } catch (Exception ignored) {}
                startScanning();
            }
            if (locOk) {
                maybeUpdateDeclination();
            }
            if (!wifiOk && !locOk) {
                Toast.makeText(this, "Permissions denied", Toast.LENGTH_SHORT).show();
            }
        }
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        final float alpha = 0.97f;

        float newAzimuth = Float.NaN;

        if (event.sensor.getType() == Sensor.TYPE_ROTATION_VECTOR) {
            float[] R = new float[9];
            try {
                SensorManager.getRotationMatrixFromVector(R, event.values);
                newAzimuth = azimuthFromRotationMatrix(R);
            } catch (Exception ignored) {}
        } else {
            if (event.sensor.getType() == Sensor.TYPE_ACCELEROMETER) {
                gravity[0] = alpha * gravity[0] + (1 - alpha) * event.values[0];
                gravity[1] = alpha * gravity[1] + (1 - alpha) * event.values[1];
                gravity[2] = alpha * gravity[2] + (1 - alpha) * event.values[2];
            }
            if (event.sensor.getType() == Sensor.TYPE_MAGNETIC_FIELD) {
                geomagnetic[0] = alpha * geomagnetic[0] + (1 - alpha) * event.values[0];
                geomagnetic[1] = alpha * geomagnetic[1] + (1 - alpha) * event.values[1];
                geomagnetic[2] = alpha * geomagnetic[2] + (1 - alpha) * event.values[2];
            }

            float[] R = new float[9];
            float[] I = new float[9];
            if (SensorManager.getRotationMatrix(R, I, gravity, geomagnetic)) {
                newAzimuth = azimuthFromRotationMatrix(R);
            }
        }

        if (!Float.isNaN(newAzimuth)) {
            float diff = newAzimuth - currentAzimuth;
            if (diff < -180) diff += 360;
            if (diff > 180) diff -= 360;

            currentAzimuth += 0.2f * diff;
            radarView.setAzimuth(currentAzimuth);
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemUI();
        Sensor rotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        if (rotationSensor != null) {
            hasRotationVector = true;
            sensorManager.registerListener(this, rotationSensor, SensorManager.SENSOR_DELAY_GAME);
        } else {
            Sensor geoRotation = sensorManager.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR);
            if (geoRotation != null) {
                hasRotationVector = true;
                sensorManager.registerListener(this, geoRotation, SensorManager.SENSOR_DELAY_GAME);
            } else {
                hasRotationVector = false;
                sensorManager.registerListener(this, sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER), SensorManager.SENSOR_DELAY_GAME);
                sensorManager.registerListener(this, sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD), SensorManager.SENSOR_DELAY_GAME);
            }
        }

        maybeUpdateDeclination();
        if (hasWifiPermission()) {
            if (Build.VERSION.SDK_INT < 33 && !isLocationEnabled()) {
                Toast.makeText(this, "Location ကို bật ပြီး ထပ်စမ်းကြည့်ပါ (Wi‑Fi scan အတွက် လိုတတ်)", Toast.LENGTH_LONG).show();
            }
            registerWifiReceiver();
            // Cached results ကိုသက်ဆိုင်သည်နှင့် ပြပေးရန်
            try { radarView.updateBlips(wifiManager.getScanResults()); } catch (Exception ignored) {}
            startScanning();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        sensorManager.unregisterListener(this);
        unregisterWifiReceiver();
        stopScanning();
    }

    private int getDisplayRotation() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                if (getDisplay() != null) {
                    return getDisplay().getRotation();
                } else {
                    return Surface.ROTATION_0;
                }
            } else {
                return getWindowManager().getDefaultDisplay().getRotation();
            }
        } catch (Exception e) {
            return Surface.ROTATION_0;
        }
    }

    private float azimuthFromRotationMatrix(float[] R) {
        float[] outR = new float[9];
        int rotation = getDisplayRotation();
        int axisX, axisY;
        switch (rotation) {
            case Surface.ROTATION_90:
                axisX = SensorManager.AXIS_Y;
                axisY = SensorManager.AXIS_MINUS_X;
                break;
            case Surface.ROTATION_180:
                axisX = SensorManager.AXIS_MINUS_X;
                axisY = SensorManager.AXIS_MINUS_Y;
                break;
            case Surface.ROTATION_270:
                axisX = SensorManager.AXIS_MINUS_Y;
                axisY = SensorManager.AXIS_X;
                break;
            case Surface.ROTATION_0:
            default:
                axisX = SensorManager.AXIS_X;
                axisY = SensorManager.AXIS_Y;
                break;
        }
        SensorManager.remapCoordinateSystem(R, axisX, axisY, outR);
        float[] orientation = new float[3];
        SensorManager.getOrientation(outR, orientation);
        float az = (float) Math.toDegrees(orientation[0]);
        // Auto: apply declination when available (True North); fallback to Magnetic if not available (declination ~ 0)
        az += declinationDeg;
        az = (az % 360f + 360f) % 360f;
        return az;
    }

    private void maybeUpdateDeclination() {
        long now = System.currentTimeMillis();
        if (now - lastDeclinationUpdateMs < DECLINATION_UPDATE_INTERVAL_MS) return;
        boolean coarseGranted = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        boolean fineGranted = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        if (!coarseGranted && !fineGranted) return; // no location permission
        try {
            LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return;
            Location loc = null;
            if (fineGranted) loc = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER);
            if (loc == null) loc = lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
            if (loc != null) {
                GeomagneticField gf = new GeomagneticField((float) loc.getLatitude(), (float) loc.getLongitude(),
                        (float) (loc.hasAltitude() ? loc.getAltitude() : 0f), now);
                declinationDeg = gf.getDeclination();
                lastDeclinationUpdateMs = now;
            }
        } catch (Exception ignored) {}
    }

    private boolean isLocationEnabled() {
        try {
            LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return false;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                return lm.isLocationEnabled();
            } else {
                return lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
            }
        } catch (Exception e) {
            return false;
        }
    }
}