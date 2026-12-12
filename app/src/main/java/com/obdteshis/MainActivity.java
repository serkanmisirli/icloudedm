package com.obdteshis;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;

import java.io.Closeable;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final UUID SPP = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    private static final int REQ_BT = 7;

    private WebView web;
    private volatile Closeable socket;
    private volatile OutputStream out;
    private final ExecutorService writer = Executors.newSingleThreadExecutor();

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(0xFF0A0D12);
        getWindow().setNavigationBarColor(0xFF0A0D12);
        web = new WebView(this);
        web.setBackgroundColor(0xFF0A0D12);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        web.setWebViewClient(new WebViewClient());
        web.addJavascriptInterface(new Bridge(), "AndroidBT");
        web.loadUrl("file:///android_asset/index.html");
        setContentView(web);
    }

    private void js(final String code) {
        runOnUiThread(() -> { if (web != null) web.evaluateJavascript(code, null); });
    }

    private void evt(String name, String msg) {
        js("window.__btEvt&&window.__btEvt(" + JSONObject.quote(name) + "," + (msg == null ? "null" : JSONObject.quote(msg)) + ")");
    }

    private boolean hasPerm() {
        return Build.VERSION.SDK_INT < 31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (code == REQ_BT) {
            boolean ok = res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED;
            js("window.__btEvt&&window.__btEvt('perm'," + ok + ")");
        }
    }

    private void closeSocket() {
        Closeable s = socket;
        socket = null;
        out = null;
        if (s != null) try { s.close(); } catch (Exception ignored) {}
    }

    @Override
    protected void onDestroy() {
        closeSocket();
        writer.shutdownNow();
        if (web != null) { web.destroy(); web = null; }
        super.onDestroy();
    }

    private class Bridge {
        @JavascriptInterface
        @SuppressLint("MissingPermission")
        public String devices() {
            try {
                if (!hasPerm()) {
                    runOnUiThread(() -> requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, REQ_BT));
                    return "{\"error\":\"PERM\"}";
                }
                BluetoothAdapter a = BluetoothAdapter.getDefaultAdapter();
                if (a == null) return "{\"error\":\"Bu telefonda Bluetooth yok\"}";
                if (!a.isEnabled()) return "{\"error\":\"Bluetooth kapalı. Telefonun Bluetooth'unu açıp tekrar dene.\"}";
                JSONArray arr = new JSONArray();
                Set<BluetoothDevice> set = a.getBondedDevices();
                if (set != null) for (BluetoothDevice d : set) {
                    JSONObject o = new JSONObject();
                    o.put("name", d.getName() == null ? "" : d.getName());
                    o.put("address", d.getAddress());
                    arr.put(o);
                }
                return arr.toString();
            } catch (Exception e) {
                return "{\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
            }
        }

        @JavascriptInterface
        @SuppressLint("MissingPermission")
        public void connect(final String address) {
            new Thread(() -> {
                closeSocket();
                BluetoothAdapter a = BluetoothAdapter.getDefaultAdapter();
                BluetoothSocket s = null;
                BluetoothDevice d;
                try {
                    d = a.getRemoteDevice(address);
                } catch (Exception e) {
                    evt("error", "Geçersiz cihaz: " + e.getMessage());
                    return;
                }
                // Android 12+ bu çağrı için ayrı izin istiyor; yetki yoksa atla
                try { a.cancelDiscovery(); } catch (Throwable ignored) {}
                String last = "";
                for (int attempt = 0; attempt < 3 && s == null; attempt++) {
                    BluetoothSocket t = null;
                    try {
                        if (attempt == 0) t = d.createRfcommSocketToServiceRecord(SPP);
                        else if (attempt == 1) t = d.createInsecureRfcommSocketToServiceRecord(SPP);
                        else {
                            // Ucuz ELM327 klonları için yedek yöntem (kanal 1)
                            Method m = d.getClass().getMethod("createRfcommSocket", int.class);
                            t = (BluetoothSocket) m.invoke(d, 1);
                        }
                        t.connect();
                        s = t;
                    } catch (Throwable e) {
                        last = String.valueOf(e.getMessage());
                        try { if (t != null) t.close(); } catch (Exception ignored) {}
                    }
                }
                if (s == null) {
                    evt("error", "Adaptöre Bluetooth ile bağlanılamadı. Adaptör takılı, kontak açık mı? Başka bir uygulama adaptöre bağlı olmasın. (" + last + ")");
                    return;
                }
                try {
                    run(s, s.getInputStream(), s.getOutputStream());
                } catch (Exception e) {
                    evt("error", "Bağlantı hatası: " + e.getMessage());
                }
            }).start();
        }

        @JavascriptInterface
        public void connectTcp(final String host, final int port) {
            new Thread(() -> {
                closeSocket();
                Socket sock = new Socket();
                try {
                    // Adaptörün Wi-Fi ağı internetsiz olduğu için soketi Wi-Fi'ye bağla
                    try {
                        ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
                        for (Network n : cm.getAllNetworks()) {
                            NetworkCapabilities c = cm.getNetworkCapabilities(n);
                            if (c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) { n.bindSocket(sock); break; }
                        }
                    } catch (Throwable ignored) {}
                    sock.connect(new InetSocketAddress(host, port), 6000);
                    sock.setTcpNoDelay(true);
                } catch (Exception e) {
                    try { sock.close(); } catch (Exception ignored) {}
                    evt("error", "Wi-Fi adaptöre bağlanılamadı (" + host + ":" + port + "). Telefon adaptörün Wi-Fi ağına bağlı mı? (" + e.getMessage() + ")");
                    return;
                }
                try {
                    run(sock, sock.getInputStream(), sock.getOutputStream());
                } catch (Exception e) {
                    evt("error", "Bağlantı hatası: " + e.getMessage());
                }
            }).start();
        }

        private void run(Closeable s, InputStream in, OutputStream o) {
            socket = s;
            out = o;
            evt("open", null);
            byte[] buf = new byte[1024];
            try {
                int n;
                while ((n = in.read(buf)) > 0) {
                    String chunk = new String(buf, 0, n, StandardCharsets.ISO_8859_1);
                    js("window.__btData&&window.__btData(" + JSONObject.quote(chunk) + ")");
                }
            } catch (Exception ignored) {}
            if (socket == s) { closeSocket(); evt("close", null); }
        }

        @JavascriptInterface
        public void write(final String data) {
            writer.execute(() -> {
                OutputStream o = out;
                if (o == null) return;
                try {
                    o.write(data.getBytes(StandardCharsets.ISO_8859_1));
                    o.flush();
                } catch (Exception e) {
                    closeSocket();
                    evt("close", null);
                }
            });
        }

        @JavascriptInterface
        public void close() {
            closeSocket();
        }
    }
}
