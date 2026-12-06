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
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelUuid;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;

import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.List;
import java.util.Queue;
import java.util.UUID;

public class HudService extends Service {
    private static final String ACTION_USB_PERM = "com.volava.hud.USB_PERMISSION";
    private static final UUID HR_SERVICE = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb");
    private static final UUID HR_CHAR = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb");
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private static final double ADC_AT_0_PCT = 1820.0;
    private static final double ADC_AT_100_PCT = 580.0;
    private static final double POWER_SCALE = 1.0;
    private static final int SMOOTH_SIZE = 8;

    private WindowManager wm;
    private TextView hudView;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    private volatile boolean running = true;
    private volatile int watts = 0;
    private volatile int rpm = 0;
    private volatile int resPct = 0;
    private volatile int bpm = 0;
    private volatile boolean usbConnected = false;

    private final Queue<Integer> adcQueue = new ArrayDeque<>();
    private UsbSerialPort serialPort;
    private BluetoothLeScanner bleScanner;
    private BluetoothGatt bluetoothGatt;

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
        hudView = new TextView(this);
        hudView.setTextColor(Color.WHITE);
        hudView.setTextSize(22);
        hudView.setPadding(28, 16, 28, 16);

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#CC111111"));
        bg.setCornerRadius(24);
        bg.setStroke(2, Color.parseColor("#44FFFFFF"));
        hudView.setBackground(bg);
        updateHudText();

        int type = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;

        final WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT);

        params.gravity = Gravity.TOP | Gravity.START;
        params.x = 40;
        params.y = 40;

        hudView.setOnTouchListener(new View.OnTouchListener() {
            private int initialX, initialY;
            private float initialTouchX, initialTouchY;
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        initialX = params.x;
                        initialY = params.y;
                        initialTouchX = event.getRawX();
                        initialTouchY = event.getRawY();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        params.x = initialX + (int) (event.getRawX() - initialTouchX);
                        params.y = initialY + (int) (event.getRawY() - initialTouchY);
                        wm.updateViewLayout(hudView, params);
                        return true;
                }
                return false;
            }
        });

        wm.addView(hudView, params);
    }

    private void updateHudText() {
        uiHandler.post(() -> {
            if (hudView == null) return;
            String hrStr = (bpm > 0) ? (bpm + " BPM") : "-- BPM";
            if (!usbConnected) {
                hudView.setText("USB WAIT  |  " + hrStr);
            } else {
                hudView.setText(String.format("%d W  |  %d RPM  |  %d%%  |  %s", watts, rpm, resPct, hrStr));
            }
        });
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

            ScanFilter filter = new ScanFilter.Builder().setServiceUuid(new ParcelUuid(HR_SERVICE)).build();
            ScanSettings settings = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
            bleScanner.startScan(Collections.singletonList(filter), settings, scanCallback);
        } catch (SecurityException ignored) {}
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            try {
                if (bleScanner != null) bleScanner.stopScan(this);
                BluetoothDevice device = result.getDevice();
                bluetoothGatt = device.connectGatt(HudService.this, true, gattCallback);
            } catch (SecurityException ignored) {}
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
                    updateHudText();
                }
            } catch (SecurityException ignored) {}
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            try {
                BluetoothGattService svc = gatt.getService(HR_SERVICE);
                if (svc == null) return;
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
            bpm = is16Bit ? ((data[1] & 0xFF) | ((data[2] & 0xFF) << 8)) : (data[1] & 0xFF);
            updateHudText();
        }
    };

    @Override
    public void onDestroy() {
        running = false;
        try { unregisterReceiver(usbReceiver); } catch (Exception ignored) {}
        try { if (serialPort != null) serialPort.close(); } catch (Exception ignored) {}
        try { if (bleScanner != null) bleScanner.stopScan(scanCallback); } catch (Exception ignored) {}
        try { if (bluetoothGatt != null) bluetoothGatt.close(); } catch (Exception ignored) {}
        if (wm != null && hudView != null) wm.removeView(hudView);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
