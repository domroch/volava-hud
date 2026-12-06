package com.volava.hud;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity {
    private static final int REQ_OVERLAY = 1001;
    private static final int REQ_PERMS = 1002;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setGravity(Gravity.CENTER);
        layout.setBackgroundColor(Color.parseColor("#121212"));
        layout.setPadding(60, 60, 60, 60);

        TextView title = new TextView(this);
        title.setText("VOLAVA FLOATING HUD");
        title.setTextColor(Color.CYAN);
        title.setTextSize(26);
        title.setPadding(0, 0, 0, 40);
        layout.addView(title);

        Button startBtn = new Button(this);
        startBtn.setText("START FLOATING HUD");
        startBtn.setTextSize(18);
        startBtn.setOnClickListener(v -> checkPermissionsAndStart());
        layout.addView(startBtn);

        Button stopBtn = new Button(this);
        stopBtn.setText("STOP HUD");
        stopBtn.setTextSize(18);
        stopBtn.setOnClickListener(v -> {
            stopService(new Intent(this, HudService.class));
            Toast.makeText(this, "HUD stopped", Toast.LENGTH_SHORT).show();
        });
        layout.addView(stopBtn);

        setContentView(layout);
    }

    private void checkPermissionsAndStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
            startActivityForResult(intent, REQ_OVERLAY);
            Toast.makeText(this, "Enable 'Draw over other apps', then tap Start again", Toast.LENGTH_LONG).show();
            return;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, REQ_PERMS);
                return;
            }
        }

        Intent svc = new Intent(this, HudService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(svc);
        } else {
            startService(svc);
        }
        Toast.makeText(this, "HUD started — open NewPipe!", Toast.LENGTH_SHORT).show();
        moveTaskToBack(true);
    }
}
