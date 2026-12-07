package com.gathin.btcontrol;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.os.Looper;
import java.lang.reflect.Method;
import java.util.Locale;

/**
 * Privileged one-shot helper executed via su + app_process for an explicit MAC address.
 * Supports SSP pairing confirmation (which stock TPM171E firmware lacks a UI for),
 * bond removal, and HDMI->A2DP AudioPatch resync via AudioSystem.
 */
public class BtPairHelper {
    public static void main(String[] args) throws Exception {
        Looper.prepareMainLooper();
        if (args.length < 2) {
            System.err.println("Usage: BtPairHelper pair|unpair|resync AA:BB:CC:DD:EE:FF");
            System.exit(2);
        }
        String cmd = args[0];
        String mac = args[1].toUpperCase(Locale.US);
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) {
            System.err.println("NO_ADAPTER");
            System.exit(3);
        }

        if ("resync".equals(cmd)) {
            BluetoothDevice dev = adapter.getRemoteDevice(mac);
            String name = dev.getName();
            if (name == null) name = "";
            Class<?> as = Class.forName("android.media.AudioSystem");
            Method setDev = as.getMethod("setDeviceConnectionState", int.class, int.class, String.class, String.class);
            int r1 = (Integer) setDev.invoke(null, 0x80, 0, mac, name);
            int r2 = (Integer) setDev.invoke(null, 0x80, 1, mac, name);
            System.out.println("RESYNC " + r1 + " " + r2);
            System.exit((r1 == 0 && r2 == 0) ? 0 : 1);
        }

        if ("unpair".equals(cmd)) {
            BluetoothDevice dev = adapter.getRemoteDevice(mac);
            boolean ok = (Boolean) BluetoothDevice.class.getMethod("removeBond").invoke(dev);
            System.out.println("UNPAIR " + ok);
            System.exit(ok ? 0 : 1);
        }

        if ("pair".equals(cmd)) {
            BluetoothDevice dev = adapter.getRemoteDevice(mac);
            if (dev.getBondState() == BluetoothDevice.BOND_BONDED) {
                System.out.println("BONDED");
                System.exit(0);
            }
            adapter.cancelDiscovery();
            boolean started = dev.createBond();
            System.out.println("STARTED=" + started);
            Method setConf = BluetoothDevice.class.getMethod("setPairingConfirmation", boolean.class);
            for (int i = 0; i < 40; i++) {
                Thread.sleep(500);
                int st = dev.getBondState();
                if (st == BluetoothDevice.BOND_BONDED) {
                    System.out.println("BONDED");
                    System.exit(0);
                }
                if (st == BluetoothDevice.BOND_NONE && i >= 6) {
                    System.out.println("FAILED");
                    System.exit(1);
                }
                if (st == BluetoothDevice.BOND_BONDING) {
                    try {
                        setConf.invoke(dev, true);
                    } catch (Throwable ignored) {}
                }
            }
            System.out.println("TIMEOUT");
            System.exit(1);
        }

        System.err.println("UNKNOWN_CMD");
        System.exit(2);
    }
}
