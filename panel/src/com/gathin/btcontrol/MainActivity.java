package com.gathin.btcontrol;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.AudioManager;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Remote-friendly TV Bluetooth Audio panel.
 * Supports stock Android 8 A2DP switching without root, and optionally uses root
 * (via su + BtPairHelper) for on-TV SSP pairing, A2DP sink priority restoration,
 * unpairing fallback, and HDMI->A2DP AudioPatch resync.
 */
public class MainActivity extends Activity {
    private static final int REQ_LOCATION = 1001;
    private static final Pattern MAC_RE = Pattern.compile("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$");

    private BluetoothAdapter adapter;
    private BluetoothA2dp a2dp;
    private BluetoothDevice target;
    private TextView status;
    private Button connect, speakers, radio;
    private boolean connectWhenReady;
    private boolean restoreVolume;
    private boolean busy;
    private long restoreAt;
    private AudioManager audio;
    private SharedPreferences prefs;
    private final Handler handler = new Handler(Looper.getMainLooper());

    // Discovery state for on-TV pairing
    private final List<BluetoothDevice> foundDevices = new ArrayList<>();
    private final Set<String> foundAddrs = new HashSet<>();
    private ArrayAdapter<String> scanAdapter;
    private AlertDialog scanDialog;
    private boolean receiverRegistered;

    private static final class RootResult {
        final int exitCode;
        final String output;
        RootResult(int exitCode, String output) {
            this.exitCode = exitCode;
            this.output = output;
        }
    }

    private final Runnable refresh = new Runnable() {
        public void run() { update(); handler.postDelayed(this, 1000); }
    };

    private final BluetoothProfile.ServiceListener listener = new BluetoothProfile.ServiceListener() {
        public void onServiceConnected(int profile, BluetoothProfile service) {
            a2dp = (BluetoothA2dp) service;
            update();
        }
        public void onServiceDisconnected(int profile) { a2dp = null; update(); }
    };

    private final BroadcastReceiver scanReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context ctx, Intent intent) {
            String act = intent.getAction();
            if (BluetoothDevice.ACTION_FOUND.equals(act)) {
                BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (dev == null || dev.getAddress() == null) return;
                if (dev.getBondState() == BluetoothDevice.BOND_BONDED) return;
                String addr = dev.getAddress().toUpperCase(Locale.US);
                if (!MAC_RE.matcher(addr).matches()) return;
                if (foundAddrs.contains(addr)) return;
                String name = dev.getName();
                BluetoothClass cls = dev.getBluetoothClass();
                int major = cls == null ? 0 : cls.getMajorDeviceClass();
                // Show named devices and all audio/video devices; skip unnamed random BLE beacons
                if ((name == null || name.trim().isEmpty()) && major != BluetoothClass.Device.Major.AUDIO_VIDEO) return;
                foundAddrs.add(addr);
                if (major == BluetoothClass.Device.Major.AUDIO_VIDEO) {
                    foundDevices.add(0, dev);
                } else {
                    foundDevices.add(dev);
                }
                refreshScanList();
            } else if (BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(act)) {
                if (scanDialog != null && scanDialog.isShowing()) {
                    scanDialog.setTitle(getString(foundDevices.isEmpty()
                        ? R.string.dialog_scan_empty
                        : R.string.dialog_scan_select));
                }
            }
        }
    };

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        audio = (AudioManager) getSystemService(AUDIO_SERVICE);
        prefs = getSharedPreferences("volume", MODE_PRIVATE);
        adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) { toast(getString(R.string.toast_bt_unavailable)); finish(); return; }
        selectDefault();

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(Color.rgb(12, 20, 30));

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = (int)(22 * getResources().getDisplayMetrics().density);
        layout.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText(R.string.app_name);
        title.setTextSize(24);
        title.setTextColor(Color.WHITE);
        layout.addView(title);

        status = new TextView(this);
        status.setTextSize(15);
        status.setMinLines(2);
        status.setPadding(0, 10, 0, 14);
        status.setTextColor(Color.rgb(160, 202, 237));
        layout.addView(status);

        connect = button(layout, getString(R.string.btn_connect), v -> {
            if (busy) return;
            if (target == null && adapter.isEnabled()) { chooseHeadset(); return; }
            connectWhenReady = true;
            restoreVolume = target != null && prefs.contains(volumeKey());
            restoreAt = 0;
            if (!adapter.isEnabled() && !adapter.enable()) {
                connectWhenReady = false;
                toast(getString(R.string.toast_bt_enable_failed));
                update();
                return;
            }
            if (target != null) {
                String mac = target.getAddress().toUpperCase(Locale.US);
                restorePriorityAsync(mac, this::update);
            } else {
                update();
            }
        });

        button(layout, getString(R.string.btn_choose), v -> chooseHeadset());

        speakers = button(layout, getString(R.string.btn_disconnect), v -> {
            rememberVolume();
            connectWhenReady = false;
            restoreVolume = false;
            if (a2dp != null) {
                for (BluetoothDevice device : a2dp.getConnectedDevices()) call("disconnect", device);
            }
            update();
        });

        button(layout, getString(R.string.btn_pair), v -> startPairFlow());
        button(layout, getString(R.string.btn_remove), v -> confirmUnpair());
        button(layout, getString(R.string.btn_resync), v -> resyncAudio());

        radio = button(layout, getString(R.string.btn_bt_off), v -> {
            rememberVolume();
            connectWhenReady = false;
            restoreVolume = false;
            boolean ok = adapter.isEnabled() ? adapter.disable() : adapter.enable();
            if (!ok) toast(getString(R.string.toast_bt_switch_failed));
            update();
        });

        TextView hint = new TextView(this);
        hint.setText(R.string.hint_panel);
        hint.setTextSize(13);
        hint.setTextColor(Color.LTGRAY);
        hint.setPadding(0, 14, 0, 0);
        layout.addView(hint);

        scroll.addView(layout);
        setContentView(scroll);
        getWindow().setGravity(Gravity.LEFT | Gravity.TOP);
        getWindow().setLayout((int)(getResources().getDisplayMetrics().widthPixels * 0.40), WindowManager.LayoutParams.MATCH_PARENT);
        adapter.getProfileProxy(this, listener, BluetoothProfile.A2DP);
        connect.requestFocus();
    }

    private String volumeKey() { return "volume_" + target.getAddress(); }

    private String deviceLabel(BluetoothDevice dev) {
        if (dev == null) return "";
        String n = dev.getName();
        return (n != null && !n.trim().isEmpty()) ? n : dev.getAddress();
    }

    private List<BluetoothDevice> headsets() {
        List<BluetoothDevice> result = new ArrayList<>();
        if (!adapter.isEnabled()) return result;
        for (BluetoothDevice d : adapter.getBondedDevices()) {
            boolean sink = false;
            ParcelUuid[] uuids = d.getUuids();
            if (uuids != null) for (ParcelUuid u : uuids)
                if (u.toString().equalsIgnoreCase("0000110b-0000-1000-8000-00805f9b34fb")) sink = true;
            BluetoothClass cls = d.getBluetoothClass();
            int type = cls == null ? 0 : cls.getDeviceClass();
            int major = cls == null ? 0 : cls.getMajorDeviceClass();
            if (sink || major == BluetoothClass.Device.Major.AUDIO_VIDEO ||
                type == BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES ||
                type == BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET ||
                type == BluetoothClass.Device.AUDIO_VIDEO_LOUDSPEAKER ||
                type == BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO ||
                (a2dp != null && a2dp.getConnectedDevices().contains(d))) result.add(d);
        }
        Collections.sort(result, (a, b) -> deviceLabel(a).compareToIgnoreCase(deviceLabel(b)));
        return result;
    }

    private void selectDefault() {
        List<BluetoothDevice> list = headsets();
        String selected = prefs.getString("selected", "");
        for (BluetoothDevice d : list) if (d.getAddress().equalsIgnoreCase(selected)) { target = d; return; }
        if (a2dp != null && !a2dp.getConnectedDevices().isEmpty()) target = a2dp.getConnectedDevices().get(0);
        else if (!list.isEmpty()) target = list.get(0);
        else target = null;
    }

    private void chooseHeadset() {
        if (!adapter.isEnabled()) { toast(getString(R.string.toast_bt_turn_on_first)); return; }
        List<BluetoothDevice> list = headsets();
        if (list.isEmpty()) { toast(getString(R.string.toast_no_paired_devices)); return; }
        String[] names = new String[list.size()];
        for (int i = 0; i < names.length; i++) {
            BluetoothDevice d = list.get(i);
            boolean conn = a2dp != null && a2dp.getConnectionState(d) == BluetoothProfile.STATE_CONNECTED;
            names[i] = (conn ? getString(R.string.tag_connected) : "") + deviceLabel(d);
        }
        new AlertDialog.Builder(this).setTitle(R.string.dialog_choose_title)
            .setItems(names, (dialog, which) -> {
                rememberVolume();
                target = list.get(which);
                prefs.edit().putString("selected", target.getAddress()).apply();
                connectWhenReady = false;
                restoreVolume = false;
                update();
            }).setNegativeButton(R.string.dialog_cancel, null).show();
    }

    private void startPairFlow() {
        if (busy) return;
        new Thread(() -> {
            RootResult probe = runRoot("id");
            boolean rooted = probe.exitCode == 0 && probe.output.contains("uid=0");
            handler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (rooted) {
                    startPairScan();
                } else {
                    openStockPairingSettings();
                }
            });
        }).start();
    }

    private void openStockPairingSettings() {
        try {
            startActivity(new Intent().setComponent(new ComponentName(
                "com.android.tv.settings", "com.android.tv.settings.accessories.AddAccessoryActivity")));
        } catch (Exception e) {
            toast(getString(R.string.toast_pairing_settings_unavailable));
        }
    }

    private void startPairScan() {
        if (busy) return;
        if (!adapter.isEnabled()) {
            adapter.enable();
            toast(getString(R.string.toast_bt_enabling_retry));
            return;
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_LOCATION);
            return;
        }
        foundDevices.clear();
        foundAddrs.clear();
        scanAdapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, new ArrayList<String>());

        IntentFilter f = new IntentFilter();
        f.addAction(BluetoothDevice.ACTION_FOUND);
        f.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
        if (!receiverRegistered) {
            registerReceiver(scanReceiver, f);
            receiverRegistered = true;
        }

        adapter.cancelDiscovery();
        boolean ok = adapter.startDiscovery();
        if (!ok) {
            stopScan();
            toast(getString(R.string.toast_scan_failed));
            return;
        }

        scanDialog = new AlertDialog.Builder(this)
            .setTitle(R.string.dialog_scanning_title)
            .setAdapter(scanAdapter, (dialog, which) -> {
                if (which >= 0 && which < foundDevices.size()) {
                    BluetoothDevice chosen = foundDevices.get(which);
                    stopScan();
                    pairDeviceWithRoot(chosen);
                }
            })
            .setNeutralButton(R.string.dialog_rescan, (d, w) -> {
                stopScan();
                handler.postDelayed(this::startPairScan, 200);
            })
            .setNegativeButton(R.string.dialog_cancel, (d, w) -> stopScan())
            .setOnCancelListener(d -> stopScan())
            .create();
        scanDialog.show();
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_LOCATION) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startPairScan();
            } else {
                toast(getString(R.string.toast_location_permission_needed));
            }
        }
    }

    private void refreshScanList() {
        if (scanAdapter == null) return;
        scanAdapter.clear();
        for (BluetoothDevice d : foundDevices) {
            String n = d.getName();
            String label = (n != null && !n.trim().isEmpty()) ? n : getString(R.string.device_unnamed);
            scanAdapter.add(label + " (" + d.getAddress() + ")");
        }
        scanAdapter.notifyDataSetChanged();
    }

    private void stopScan() {
        if (adapter != null && adapter.isDiscovering()) adapter.cancelDiscovery();
        if (receiverRegistered) {
            try { unregisterReceiver(scanReceiver); } catch (Exception ignored) {}
            receiverRegistered = false;
        }
    }

    private void pairDeviceWithRoot(BluetoothDevice dev) {
        String mac = dev.getAddress().toUpperCase(Locale.US);
        if (!MAC_RE.matcher(mac).matches()) { toast(getString(R.string.toast_invalid_mac)); return; }
        String label = deviceLabel(dev);
        busy = true;
        status.setText(getString(R.string.status_pairing, label));
        toast(getString(R.string.toast_pairing_started, label));
        String apk = shellQuote(getPackageCodePath());
        new Thread(() -> {
            String cmd = "CLASSPATH=" + apk + " app_process /system/bin com.gathin.btcontrol.BtPairHelper pair " + mac
                + " && settings put global bluetooth_a2dp_sink_priority_" + mac + " 1000";
            RootResult res = runRoot(cmd);
            boolean bonded = res.output.contains("BONDED");
            handler.post(() -> {
                busy = false;
                if (isFinishing() || isDestroyed()) return;
                if (bonded) {
                    target = adapter.getRemoteDevice(mac);
                    prefs.edit().putString("selected", mac).apply();
                    toast(getString(R.string.toast_paired_ok, label));
                    connectWhenReady = true;
                    restoreVolume = false;
                } else {
                    toast(getString(R.string.toast_pairing_failed));
                }
                update();
            });
        }).start();
    }

    private void confirmUnpair() {
        if (busy) return;
        if (!adapter.isEnabled()) { toast(getString(R.string.toast_bt_turn_on_first)); return; }
        List<BluetoothDevice> list = headsets();
        if (list.isEmpty()) { toast(getString(R.string.toast_no_devices_to_remove)); return; }
        String[] names = new String[list.size()];
        for (int i = 0; i < names.length; i++) {
            BluetoothDevice d = list.get(i);
            names[i] = deviceLabel(d) + " (" + d.getAddress() + ")";
        }
        new AlertDialog.Builder(this).setTitle(R.string.dialog_remove_title)
            .setItems(names, (d, which) -> {
                BluetoothDevice dev = list.get(which);
                String mac = dev.getAddress().toUpperCase(Locale.US);
                if (!MAC_RE.matcher(mac).matches()) return;
                String label = deviceLabel(dev);
                boolean directOk = false;
                try {
                    directOk = (Boolean) BluetoothDevice.class.getMethod("removeBond").invoke(dev);
                } catch (Exception ignored) {}
                if (directOk) {
                    if (target != null && target.getAddress().equalsIgnoreCase(mac)) target = null;
                    toast(getString(R.string.toast_removed_ok, label));
                    selectDefault();
                    update();
                    return;
                }
                busy = true;
                String apk = shellQuote(getPackageCodePath());
                new Thread(() -> {
                    RootResult res = runRoot("CLASSPATH=" + apk + " app_process /system/bin com.gathin.btcontrol.BtPairHelper unpair " + mac);
                    handler.post(() -> {
                        busy = false;
                        if (isFinishing() || isDestroyed()) return;
                        if (res.output.contains("UNPAIR true")) {
                            if (target != null && target.getAddress().equalsIgnoreCase(mac)) target = null;
                            toast(getString(R.string.toast_removed_ok, label));
                        } else if (res.exitCode != 0 && !res.output.contains("UNPAIR")) {
                            toast(getString(R.string.toast_root_required));
                        } else {
                            toast(getString(R.string.toast_remove_failed));
                        }
                        selectDefault();
                        update();
                    });
                }).start();
            }).setNegativeButton(R.string.dialog_cancel, null).show();
    }

    private void resyncAudio() {
        if (busy) return;
        BluetoothDevice dev = target;
        if (a2dp != null && !a2dp.getConnectedDevices().isEmpty()) dev = a2dp.getConnectedDevices().get(0);
        if (dev == null) { toast(getString(R.string.toast_no_connected_a2dp)); return; }
        String mac = dev.getAddress().toUpperCase(Locale.US);
        if (!MAC_RE.matcher(mac).matches()) return;
        busy = true;
        String apk = shellQuote(getPackageCodePath());
        new Thread(() -> {
            RootResult res = runRoot("CLASSPATH=" + apk + " app_process /system/bin com.gathin.btcontrol.BtPairHelper resync " + mac);
            handler.post(() -> {
                busy = false;
                if (isFinishing() || isDestroyed()) return;
                if (res.output.contains("RESYNC 0 0")) {
                    toast(getString(R.string.toast_resync_ok));
                } else if (res.exitCode != 0 && !res.output.contains("RESYNC")) {
                    toast(getString(R.string.toast_root_required));
                } else {
                    toast(getString(R.string.toast_resync_failed));
                }
                update();
            });
        }).start();
    }

    private void restorePriorityAsync(String mac, Runnable done) {
        if (!MAC_RE.matcher(mac).matches()) { done.run(); return; }
        new Thread(() -> {
            // Best-effort: silently skipped on unrooted TVs
            runRoot("settings put global bluetooth_a2dp_sink_priority_" + mac + " 1000");
            handler.post(done);
        }).start();
    }

    private static String shellQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private RootResult runRoot(String shellCmd) {
        StringBuilder sb = new StringBuilder();
        int rc = -1;
        try {
            java.lang.Process p = new ProcessBuilder("su", "-c", shellCmd).redirectErrorStream(true).start();
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append('\n');
            rc = p.waitFor();
        } catch (Exception e) {
            android.util.Log.d("BtControl", "runRoot unavailable: " + e.getMessage());
        }
        return new RootResult(rc, sb.toString());
    }

    private Button button(LinearLayout parent, String text, View.OnClickListener action) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(17);
        b.setOnClickListener(action);
        float density = getResources().getDisplayMetrics().density;
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, (int)(50 * density));
        p.bottomMargin = (int)(5 * density);
        parent.addView(b, p);
        return b;
    }

    private boolean call(String method, BluetoothDevice device) {
        try {
            boolean ok = (Boolean) BluetoothA2dp.class.getMethod(method, BluetoothDevice.class).invoke(a2dp, device);
            if (!ok) toast(getString(R.string.toast_request_rejected));
            return ok;
        } catch (Exception e) {
            toast(getString(R.string.toast_request_failed));
            android.util.Log.e("BtControl", method, e);
            return false;
        }
    }

    private void toast(String message) { Toast.makeText(this, message, Toast.LENGTH_SHORT).show(); }

    private boolean isBluetoothRoute() {
        try {
            int devices = (Integer) Class.forName("android.media.AudioSystem")
                .getMethod("getDevicesForStream", int.class).invoke(null, AudioManager.STREAM_MUSIC);
            return (devices & 0x380) != 0 && (devices & 2) == 0;
        } catch (Exception e) { return false; }
    }

    private void rememberVolume() {
        if (!restoreVolume && target != null && a2dp != null
            && a2dp.getConnectionState(target) == BluetoothProfile.STATE_CONNECTED && isBluetoothRoute()) {
            prefs.edit().putInt(volumeKey(), audio.getStreamVolume(AudioManager.STREAM_MUSIC)).apply();
        }
    }

    private void update() {
        if (status == null || adapter == null || busy) return;
        if (target == null && adapter.isEnabled()) selectDefault();
        boolean on = adapter.isEnabled();
        int state = a2dp == null || target == null ? BluetoothProfile.STATE_DISCONNECTED : a2dp.getConnectionState(target);
        if (restoreVolume && state == BluetoothProfile.STATE_CONNECTED && isBluetoothRoute()) {
            if (restoreAt == 0) restoreAt = SystemClock.uptimeMillis() + 2000;
            if (SystemClock.uptimeMillis() >= restoreAt) {
                audio.setStreamVolume(AudioManager.STREAM_MUSIC,
                    Math.min(prefs.getInt(volumeKey(), audio.getStreamVolume(AudioManager.STREAM_MUSIC)),
                        audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)), 0);
                restoreVolume = false;
            }
        }
        if (connectWhenReady && on && a2dp != null) {
            connectWhenReady = false;
            if (target == null) { restoreVolume = false; chooseHeadset(); }
            else if (target.getBondState() != BluetoothDevice.BOND_BONDED) toast(getString(R.string.toast_pair_first));
            else if (state != BluetoothProfile.STATE_CONNECTED) {
                call("connect", target);
                state = BluetoothProfile.STATE_CONNECTING;
            }
        }
        status.setText(!on ? getString(R.string.status_bt_off) :
            state == BluetoothProfile.STATE_CONNECTED ? getString(R.string.status_connected, deviceLabel(target)) :
            state == BluetoothProfile.STATE_CONNECTING ? getString(R.string.status_connecting) :
            state == BluetoothProfile.STATE_DISCONNECTING ? getString(R.string.status_disconnecting) :
            target == null ? getString(R.string.status_choose_or_pair) : getString(R.string.status_disconnected, deviceLabel(target)));
        radio.setText(on ? R.string.btn_bt_off : R.string.btn_bt_on);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        finish();
    }

    @Override public void onResume() { super.onResume(); handler.post(refresh); }
    @Override public void onPause() { rememberVolume(); handler.removeCallbacks(refresh); super.onPause(); }
    @Override public void onDestroy() {
        stopScan();
        if (a2dp != null) adapter.closeProfileProxy(BluetoothProfile.A2DP, a2dp);
        super.onDestroy();
    }
}
