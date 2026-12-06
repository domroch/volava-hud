package com.volava.hud;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelUuid;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Locale;
import java.util.Queue;
import java.util.UUID;

public class HudService extends Service {
    private static final String ACTION_USB_PERM = "com.volava.hud.USB_PERMISSION";
    private static final UUID HR_SERVICE = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb");
    private static final UUID HR_CHAR = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb");
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private static final String[] HR_NAME_KEYWORDS = {
        "hrm", "hr", "heart", "polar", "garmin", "wahoo", "tickr",
        "coospo", "magene", "suunto", "scosche", "moofit", "xoss",
        "igpsport", "kalenji", "geonaute", "decathlon", "myzone", "vlv"
    };

    // Calibration constants
    private static final double ADC_AT_0_PCT = 1820.0;
    private static final double ADC_AT_100_PCT = 580.0;
    private static final double POWER_SCALE = 1.0;
    private static final int MAX_HR = 165;
    private static final int SMOOTH_SIZE = 8;

    private WindowManager wm;
    private WindowManager.LayoutParams wmParams;
    private LinearLayout rootBar;
    private LinearLayout metricsContainer;
    private TextView btnReset, btnCollapse;

    // Metric TextViews
    private TextView tvHrLabel, tvHrVal, tvHrPct;
    private View hrZoneBar;
    private TextView tvTimeVal, tvCalVal, tvDistVal;
    private TextView tvRpmVal, tvRpmSub, tvSpeedVal;
    private TextView tvWattsVal, tvWattsSub, tvKjVal;
    private TextView tvResVal, tvResSub;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    private volatile boolean running = true;
    private volatile boolean usbConnected = false;
    private volatile boolean bleConnecting = false;
    private boolean collapsed = false;

    // Live telemetry
    private volatile int watts = 0;
    private volatile int rpm = 0;
    private volatile int resPct = 0;
    private volatile int bpm = 0;
    private volatile int lastRawBpm = 0;
    private volatile String hrDeviceName = "";

    // Session accumulators
    private int activeSeconds = 0;
    private double totalKj = 0.0;
    private double distanceKm = 0.0;
    private double speedKmh = 0.0;
    private long sumRpm = 0, sumWatts = 0, sumRes = 0;
    private int maxRpm = 0, maxWatts = 0, maxRes = 0;

    private final Queue<Integer> adcQueue = new ArrayDeque<>();
    private UsbSerialPort serialPort;
    private BluetoothLeScanner bleScanner;
    private BluetoothGatt bluetoothGatt;

    private final Runnable sessionTicker = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            if (rpm > 0) {
                activeSeconds++;
                sumRpm += rpm;
                sumWatts += watts;
                sumRes += resPct;
                if (rpm > maxRpm) maxRpm = rpm;
                if (watts > maxWatts) maxWatts = watts;
                if (resPct > maxRes) maxRes = resPct;

                totalKj += watts / 1000.0;
                speedKmh = (watts > 0) ? Math.min(60.0, 12.0 + Math.pow(watts, 0.45) * 2.1) : 0.0;
                distanceKm += speedKmh / 3600.0;
            } else {
                speedKmh = 0.0;
            }
            updateHudText();
            uiHandler.postDelayed(this, 1000);
        }
    };

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (ACTION_USB_PERM.equals(intent.getAction())) {
                if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                    startUsbThread();
                }
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        startForegroundNotification();
        createOverlay();
        registerReceiver(usbReceiver, new IntentFilter(ACTION_USB_PERM));
        initUsb();
        initBleHeartRate();
        uiHandler.postDelayed(sessionTicker, 1000);
    }

    private void startForegroundNotification() {
        String channelId = "volava_hud_channel";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(channelId, "Volava HUD", NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
            Notification n = new Notification.Builder(this, channelId)
                    .setContentTitle("Volava HUD Active")
                    .setContentText("Reading bike telemetry & heart rate")
                    .setSmallIcon(android.R.drawable.ic_media_play)
                    .build();
            startForeground(1, n);
        }
    }

    private void createOverlay() {
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);

        rootBar = new LinearLayout(this);
        rootBar.setOrientation(LinearLayout.HORIZONTAL);
        rootBar.setGravity(Gravity.CENTER_VERTICAL);
        rootBar.setPadding(dp(10), dp(6), dp(10), dp(6));

        GradientDrawable barBg = new GradientDrawable();
        barBg.setColor(Color.parseColor("#BF12151A"));
        barBg.setCornerRadius(dp(16));
        barBg.setStroke(dp(1), Color.parseColor("#33FFFFFF"));
        rootBar.setBackground(barBg);

        metricsContainer = new LinearLayout(this);
        metricsContainer.setOrientation(LinearLayout.HORIZONTAL);
        metricsContainer.setGravity(Gravity.CENTER_VERTICAL);
        metricsContainer.setLayoutParams(wrapParams());

        // 1. Heart Rate Block (tap to force BLE rescan)
        LinearLayout hrCol = makeColumn(90);
        hrCol.setOnClickListener(v -> restartBleScan());
        tvHrLabel = makeLabel("HEART RATE");
        hrCol.addView(tvHrLabel);
        LinearLayout hrRow = new LinearLayout(this);
        hrRow.setOrientation(LinearLayout.HORIZONTAL);
        hrRow.setGravity(Gravity.BOTTOM);
        hrRow.setLayoutParams(wrapParams());
        tvHrVal = makeBigValue("--");
        tvHrPct = makeSubText(" 0%");
        hrRow.addView(tvHrVal);
        hrRow.addView(tvHrPct);
        hrCol.addView(hrRow);
        hrZoneBar = new View(this);
        LinearLayout.LayoutParams zbParams = new LinearLayout.LayoutParams(dp(72), dp(4));
        zbParams.topMargin = dp(3);
        hrZoneBar.setLayoutParams(zbParams);
        GradientDrawable zbBg = new GradientDrawable();
        zbBg.setColor(Color.parseColor("#9E9E9E"));
        zbBg.setCornerRadius(dp(2));
        hrZoneBar.setBackground(zbBg);
        hrCol.addView(hrZoneBar);
        metricsContainer.addView(hrCol);
        metricsContainer.addView(makeDivider());

        // 2. Time / Calories / Distance Block
        LinearLayout tripCol = makeColumn(88);
        tvTimeVal = makeLabel("00:00");
        tvTimeVal.setTextColor(Color.parseColor("#CFD8DC"));
        tripCol.addView(tvTimeVal);
        tvCalVal = makeMedValue("0 kcal");
        tvDistVal = makeSubText("0.0 km");
        tripCol.addView(tvCalVal);
        tripCol.addView(tvDistVal);
        metricsContainer.addView(tripCol);
        metricsContainer.addView(makeDivider());

        // 3. Cadence & Speed Block
        LinearLayout rpmCol = makeColumn(104);
        LinearLayout rpmTop = new LinearLayout(this);
        rpmTop.setOrientation(LinearLayout.HORIZONTAL);
        rpmTop.setLayoutParams(wrapParams());
        rpmTop.addView(makeLabel("RPM  "));
        tvSpeedVal = makeLabel("0 km/h");
        tvSpeedVal.setTextColor(Color.parseColor("#4DD0E1"));
        rpmTop.addView(tvSpeedVal);
        rpmCol.addView(rpmTop);
        tvRpmVal = makeBigValue("0");
        tvRpmSub = makeSubText("M 0 | X 0");
        rpmCol.addView(tvRpmVal);
        rpmCol.addView(tvRpmSub);
        metricsContainer.addView(rpmCol);
        metricsContainer.addView(makeDivider());

        // 4. Power & kJ Block
        LinearLayout pwrCol = makeColumn(104);
        LinearLayout pwrTop = new LinearLayout(this);
        pwrTop.setOrientation(LinearLayout.HORIZONTAL);
        pwrTop.setLayoutParams(wrapParams());
        pwrTop.addView(makeLabel("PWR  "));
        tvKjVal = makeLabel("0 kJ");
        tvKjVal.setTextColor(Color.parseColor("#FFD54F"));
        pwrTop.addView(tvKjVal);
        pwrCol.addView(pwrTop);
        tvWattsVal = makeBigValue("0 W");
        tvWattsSub = makeSubText("M 0 | X 0");
        pwrCol.addView(tvWattsVal);
        pwrCol.addView(tvWattsSub);
        metricsContainer.addView(pwrCol);
        metricsContainer.addView(makeDivider());

        // 5. Resistance Block
        LinearLayout resCol = makeColumn(86);
        resCol.addView(makeLabel("RESIST"));
        tvResVal = makeBigValue("0%");
        tvResSub = makeSubText("M 0 | X 0");
        resCol.addView(tvResVal);
        resCol.addView(tvResSub);
        metricsContainer.addView(resCol);
        metricsContainer.addView(makeDivider());

        rootBar.addView(metricsContainer);

        // 6. Control Buttons (Reset, Home, Collapse)
        LinearLayout ctrlCol = new LinearLayout(this);
        ctrlCol.setOrientation(LinearLayout.HORIZONTAL);
        ctrlCol.setGravity(Gravity.CENTER_VERTICAL);
        ctrlCol.setLayoutParams(wrapParams());

        btnReset = makeActionButton("RST", "#37474F", dp(46));
        btnReset.setOnClickListener(v -> resetSession());
        ctrlCol.addView(btnReset);

        TextView btnHome = makeActionButton("⌂", "#1565C0", dp(34));
        btnHome.setOnClickListener(v -> goHome());
        ctrlCol.addView(btnHome);

        btnCollapse = makeActionButton("▼", "#263238", dp(34));
        btnCollapse.setOnClickListener(v -> toggleCollapse());
        ctrlCol.addView(btnCollapse);

        rootBar.addView(ctrlCol);

        int type = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;

        wmParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT);

        DisplayMetrics dm = getResources().getDisplayMetrics();
        wmParams.gravity = Gravity.TOP | Gravity.START;
        wmParams.x = dp(16);
        wmParams.y = Math.max(dp(20), dm.heightPixels - dp(105));

        metricsContainer.setOnTouchListener(new View.OnTouchListener() {
            private int initialX, initialY;
            private float initialTouchX, initialTouchY;
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        initialX = wmParams.x;
                        initialY = wmParams.y;
                        initialTouchX = event.getRawX();
                        initialTouchY = event.getRawY();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        wmParams.x = initialX + (int) (event.getRawX() - initialTouchX);
                        wmParams.y = initialY + (int) (event.getRawY() - initialTouchY);
                        wm.updateViewLayout(rootBar, wmParams);
                        return true;
                }
                return false;
            }
        });

        wm.addView(rootBar, wmParams);
        updateHudText();
    }

    private LinearLayout.LayoutParams wrapParams() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout makeColumn(int widthDp) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(6), dp(2), dp(6), dp(2));
        col.setLayoutParams(new LinearLayout.LayoutParams(dp(widthDp), LinearLayout.LayoutParams.WRAP_CONTENT));
        return col;
    }

    private View makeDivider() {
        View v = new View(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(1), dp(38));
        lp.leftMargin = dp(4);
        lp.rightMargin = dp(4);
        v.setLayoutParams(lp);
        v.setBackgroundColor(Color.parseColor("#2AFFFFFF"));
        return v;
    }

    private TextView makeLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#90A4AE"));
        tv.setTextSize(9);
        tv.setSingleLine(true);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setLayoutParams(wrapParams());
        return tv;
    }

    private TextView makeBigValue(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(20);
        tv.setSingleLine(true);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setLayoutParams(wrapParams());
        return tv;
    }

    private TextView makeMedValue(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(15);
        tv.setSingleLine(true);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setLayoutParams(wrapParams());
        return tv;
    }

    private TextView makeSubText(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#B0BEC5"));
        tv.setTextSize(10);
        tv.setSingleLine(true);
        tv.setLayoutParams(wrapParams());
        return tv;
    }

    private TextView makeActionButton(String symbol, String bgHex, int widthPx) {
        TextView btn = new TextView(this);
        btn.setText(symbol);
        btn.setTextColor(Color.WHITE);
        btn.setTextSize(symbol.length() > 1 ? 11 : 16);
        btn.setGravity(Gravity.CENTER);
        btn.setSingleLine(true);
        btn.setTypeface(null, Typeface.BOLD);

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(bgHex));
        bg.setCornerRadius(dp(10));
        btn.setBackground(bg);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(widthPx, dp(34));
        lp.leftMargin = dp(5);
        btn.setLayoutParams(lp);
        return btn;
    }

    private int dp(int value) {
        float density = getResources().getDisplayMetrics().density;
        return Math.round(value * density);
    }

    private void resetSession() {
        activeSeconds = 0;
        totalKj = 0.0;
        distanceKm = 0.0;
        speedKmh = 0.0;
        sumRpm = 0;
        sumWatts = 0;
        sumRes = 0;
        maxRpm = 0;
        maxWatts = 0;
        maxRes = 0;
        updateHudText();
        showToast("Session counters reset");
    }

    private void restartBleScan() {
        try {
            if (bleScanner != null) bleScanner.stopScan(scanCallback);
            if (bluetoothGatt != null) {
                bluetoothGatt.close();
                bluetoothGatt = null;
            }
        } catch (SecurityException ignored) {}
        bpm = 0;
        lastRawBpm = 0;
        hrDeviceName = "";
        bleConnecting = false;
        showToast("Scanning for HR strap...");
        updateHudText();
        initBleHeartRate();
    }

    private void goHome() {
        Intent home = new Intent(Intent.ACTION_MAIN);
        home.addCategory(Intent.CATEGORY_HOME);
        home.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(home);
    }

    private void toggleCollapse() {
        collapsed = !collapsed;
        metricsContainer.setVisibility(collapsed ? View.GONE : View.VISIBLE);
        btnReset.setVisibility(collapsed ? View.GONE : View.VISIBLE);
        btnCollapse.setText(collapsed ? "▲" : "▼");
        wm.updateViewLayout(rootBar, wmParams);
    }

    private int getHrZoneColor(int hrPct) {
        if (hrPct < 60) return Color.parseColor("#9E9E9E");
        if (hrPct < 70) return Color.parseColor("#42A5F5");
        if (hrPct < 80) return Color.parseColor("#66BB6A");
        if (hrPct < 90) return Color.parseColor("#FFCA28");
        return Color.parseColor("#EF5350");
    }

    private void setZoneBarColor(int color) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(2));
        hrZoneBar.setBackground(bg);
    }

    private void updateHudText() {
        uiHandler.post(() -> {
            if (rootBar == null) return;

            tvHrLabel.setText(hrDeviceName.isEmpty() ? "HEART RATE" : ("HR: " + hrDeviceName));
            if (bpm > 0) {
                int hrPct = Math.min(100, (int) Math.round((bpm * 100.0) / MAX_HR));
                tvHrVal.setText(String.valueOf(bpm));
                tvHrPct.setText(String.format(Locale.US, " %d%%", hrPct));
                setZoneBarColor(getHrZoneColor(hrPct));
            } else {
                tvHrVal.setText("--");
                tvHrPct.setText(" 0%");
                setZoneBarColor(Color.parseColor("#9E9E9E"));
            }

            int mins = activeSeconds / 60;
            int secs = activeSeconds % 60;
            tvTimeVal.setText(String.format(Locale.US, "%02d:%02d", mins, secs));
            tvCalVal.setText(String.format(Locale.US, "%d kcal", (int) Math.round(totalKj)));
            tvDistVal.setText(String.format(Locale.US, "%.1f km", distanceKm));

            int medRpm = (activeSeconds > 0) ? (int) (sumRpm / activeSeconds) : 0;
            int medWatts = (activeSeconds > 0) ? (int) (sumWatts / activeSeconds) : 0;
            int medRes = (activeSeconds > 0) ? (int) (sumRes / activeSeconds) : 0;

            if (!usbConnected) {
                tvRpmVal.setText("USB");
                tvWattsVal.setText("WAIT");
                tvResVal.setText("--");
            } else {
                tvRpmVal.setText(String.valueOf(rpm));
                tvSpeedVal.setText(String.format(Locale.US, "%.0f km/h", speedKmh));
                tvRpmSub.setText(String.format(Locale.US, "M %d | X %d", medRpm, maxRpm));

                tvWattsVal.setText(String.format(Locale.US, "%d W", watts));
                tvKjVal.setText(String.format(Locale.US, "%.0f kJ", totalKj));
                tvWattsSub.setText(String.format(Locale.US, "M %d | X %d", medWatts, maxWatts));

                tvResVal.setText(String.format(Locale.US, "%d%%", resPct));
                tvResSub.setText(String.format(Locale.US, "M %d | X %d", medRes, maxRes));
            }
        });
    }

    private void showToast(String msg) {
        uiHandler.post(() -> Toast.makeText(HudService.this, msg, Toast.LENGTH_SHORT).show());
    }

    private void initUsb() {
        UsbManager manager = (UsbManager) getSystemService(Context.USB_SERVICE);
        List<UsbSerialDriver> drivers = UsbSerialProber.getDefaultProber().findAllDrivers(manager);
        if (drivers.isEmpty()) return;

        UsbDevice device = drivers.get(0).getDevice();
        if (manager.hasPermission(device)) {
            startUsbThread();
        } else {
            int flags = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) ? PendingIntent.FLAG_IMMUTABLE : 0;
            PendingIntent pi = PendingIntent.getBroadcast(this, 0, new Intent(ACTION_USB_PERM), flags);
            manager.requestPermission(device, pi);
        }
    }

    private void startUsbThread() {
        new Thread(() -> {
            try {
                UsbManager manager = (UsbManager) getSystemService(Context.USB_SERVICE);
                List<UsbSerialDriver> drivers = UsbSerialProber.getDefaultProber().findAllDrivers(manager);
                if (drivers.isEmpty()) return;

                UsbSerialDriver driver = drivers.get(0);
                UsbDeviceConnection conn = manager.openDevice(driver.getDevice());
                if (conn == null) return;

                serialPort = driver.getPorts().get(0);
                serialPort.open(conn);
                serialPort.setParameters(19200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE);
                usbConnected = true;
                updateHudText();

                byte[] buf = new byte[64];
                StringBuilder sb = new StringBuilder();
                while (running) {
                    int len = serialPort.read(buf, 500);
                    for (int i = 0; i < len; i++) {
                        char c = (char) (buf[i] & 0xFF);
                        if (c == '$') {
                            parsePacket(sb.toString().trim());
                            sb.setLength(0);
                        } else {
                            sb.append(c);
                            if (sb.length() > 32) sb.setLength(0);
                        }
                    }
                }
            } catch (Exception ignored) {
                usbConnected = false;
                updateHudText();
            }
        }).start();
    }

    private void parsePacket(String line) {
        if (line.length() != 13) return;
        for (int i = 0; i < 13; i++) {
            if (!Character.isDigit(line.charAt(i))) return;
        }
        int asciiSum = 0;
        for (int i = 0; i < 11; i++) asciiSum += line.charAt(i);
        int expected = asciiSum % 100;
        int actual = Integer.parseInt(line.substring(11, 13));
        if (expected != actual) return;

        int rawRes = Integer.parseInt(line.substring(4, 8));
        int currentRpm = Integer.parseInt(line.substring(8, 11));

        adcQueue.add(rawRes);
        if (adcQueue.size() > SMOOTH_SIZE) adcQueue.poll();
        double sum = 0;
        for (int v : adcQueue) sum += v;
        double avgAdc = sum / adcQueue.size();

        int pct = (int) Math.round(((ADC_AT_0_PCT - avgAdc) / (ADC_AT_0_PCT - ADC_AT_100_PCT)) * 100.0);
        pct = Math.max(0, Math.min(100, pct));

        int w = 0;
        if (currentRpm > 0) {
            double cadenceFactor = Math.pow(currentRpm / 80.0, 1.6);
            double resLoad = 25.0 + (1.3 * pct) + (0.03 * pct * pct);
            w = (int) Math.round(cadenceFactor * resLoad * POWER_SCALE);
        }

        this.rpm = currentRpm;
        this.resPct = pct;
        this.watts = w;
        updateHudText();
    }

    private void initBleHeartRate() {
        try {
            BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter adapter = (bm != null) ? bm.getAdapter() : null;
            if (adapter == null || !adapter.isEnabled()) return;

            bleScanner = adapter.getBluetoothLeScanner();
            if (bleScanner == null) return;

            bleConnecting = false;
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build();
            bleScanner.startScan(null, settings, scanCallback);
        } catch (SecurityException ignored) {}
    }

    private boolean isLikelyHeartRateDevice(ScanResult result) {
        ScanRecord record = result.getScanRecord();
        if (record != null) {
            List<ParcelUuid> uuids = record.getServiceUuids();
            if (uuids != null) {
                for (ParcelUuid u : uuids) {
                    if (HR_SERVICE.equals(u.getUuid())) return true;
                }
            }
        }
        String name = null;
        try {
            name = result.getDevice().getName();
        } catch (SecurityException ignored) {}
        if (name == null && record != null) name = record.getDeviceName();
        if (name == null) return false;

        String lower = name.toLowerCase(Locale.US);
        for (String kw : HR_NAME_KEYWORDS) {
            if (lower.contains(kw)) return true;
        }
        return false;
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            if (bleConnecting || !isLikelyHeartRateDevice(result)) return;
            try {
                bleConnecting = true;
                if (bleScanner != null) bleScanner.stopScan(this);
                BluetoothDevice device = result.getDevice();
                String rawName = device.getName();
                if (rawName != null && !rawName.trim().isEmpty()) {
                    String trimmed = rawName.trim();
                    hrDeviceName = trimmed.length() > 8 ? trimmed.substring(0, 8) : trimmed;
                } else {
                    hrDeviceName = "BLE HR";
                }
                showToast("Connecting HR: " + (rawName != null ? rawName : device.getAddress()));
                updateHudText();
                bluetoothGatt = device.connectGatt(HudService.this, true, gattCallback);
            } catch (SecurityException ignored) {
                bleConnecting = false;
            }
        }
    };

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
            try {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    gatt.discoverServices();
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    bpm = 0;
                    lastRawBpm = 0;
                    hrDeviceName = "";
                    bleConnecting = false;
                    updateHudText();
                }
            } catch (SecurityException ignored) {}
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            try {
                BluetoothGattService svc = gatt.getService(HR_SERVICE);
                if (svc == null) {
                    hrDeviceName = "";
                    updateHudText();
                    gatt.close();
                    bluetoothGatt = null;
                    initBleHeartRate();
                    return;
                }
                BluetoothGattCharacteristic ch = svc.getCharacteristic(HR_CHAR);
                if (ch == null) return;
                gatt.setCharacteristicNotification(ch, true);
                BluetoothGattDescriptor desc = ch.getDescriptor(CCCD);
                if (desc != null) {
                    desc.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                    gatt.writeDescriptor(desc);
                }
            } catch (SecurityException ignored) {}
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic ch) {
            byte[] data = ch.getValue();
            if (data == null || data.length < 2) return;
            boolean is16Bit = (data[0] & 0x01) != 0;
            int raw = is16Bit ? ((data[1] & 0xFF) | ((data[2] & 0xFF) << 8)) : (data[1] & 0xFF);
            if (raw < 30 || raw > 230) return;

            if (lastRawBpm > 0) {
                bpm = Math.round((lastRawBpm + raw) / 2.0f);
            } else {
                bpm = raw;
            }
            lastRawBpm = raw;
            updateHudText();
        }
    };

    @Override
    public void onDestroy() {
        running = false;
        uiHandler.removeCallbacks(sessionTicker);
        try { unregisterReceiver(usbReceiver); } catch (Exception ignored) {}
        try { if (serialPort != null) serialPort.close(); } catch (Exception ignored) {}
        try { if (bleScanner != null) bleScanner.stopScan(scanCallback); } catch (Exception ignored) {}
        try { if (bluetoothGatt != null) bluetoothGatt.close(); } catch (Exception ignored) {}
        if (wm != null && rootBar != null) wm.removeView(rootBar);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
