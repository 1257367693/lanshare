package com.lanshare.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * LAN Share 安卓壳：启动即自动发现同一网络内的电脑端服务并打开，
 * 省掉扫码/输入地址；发现失败时提供手动输入与重新搜索。
 */
public class MainActivity extends Activity {

    private static final String PREFS = "lanshare";
    private static final String KEY_URL = "last_url";
    private static final int REQ_FILE = 1001;
    private static final int REQ_BIG = 1002;

    private WebView webView;
    private View statusPanel;
    private TextView statusText;
    private ProgressBar progress;
    private EditText manualInput;

    private android.webkit.ValueCallback<Uri[]> fileCallback;
    private final ExecutorService pool = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean pageLoaded = false;
    private boolean discovering = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        webView = findViewById(R.id.webview);
        statusPanel = findViewById(R.id.status_panel);
        statusText = findViewById(R.id.status_text);
        progress = findViewById(R.id.progress);
        manualInput = findViewById(R.id.manual_input);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setUserAgentString(s.getUserAgentString() + " LanShareApp/1.0");

        CookieManager.getInstance().setAcceptCookie(true);
        webView.addJavascriptInterface(new Bridge(this), "LanShareAndroid");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                pageLoaded = false;
                // 告诉页面：运行在原生壳里，下载走系统下载器
                view.evaluateJavascript("window.__LANSHARE_APP__=true;", null);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                pageLoaded = true;
                hideStatus();
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request != null && request.isForMainFrame()) {
                    // 网络环境变了 / 电脑端换了 IP：自动重新发现
                    startDiscovery(true);
                }
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view,
                                             android.webkit.ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (fileCallback != null) {
                    fileCallback.onReceiveValue(null);
                }
                fileCallback = callback;

                Intent intent;
                try {
                    intent = params != null ? params.createIntent() : null;
                } catch (Exception e) {
                    intent = null;
                }
                if (intent == null) {
                    intent = new Intent(Intent.ACTION_GET_CONTENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("*/*");
                }
                // 关键：允许一次选多个文件，且打开的是「文件」选择器而不是只有相机
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try {
                    startActivityForResult(Intent.createChooser(intent, getString(R.string.pick_file)), REQ_FILE);
                    return true;
                } catch (Exception e) {
                    fileCallback = null;
                    return false;
                }
            }

            @Override
            public boolean onJsAlert(WebView view, String url, String message, final JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(message)
                        .setPositiveButton(R.string.ok, (d, w) -> result.confirm())
                        .setOnCancelListener(d -> result.cancel())
                        .show();
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView view, String url, String message, final JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(message)
                        .setPositiveButton(R.string.ok, (d, w) -> result.confirm())
                        .setNegativeButton(R.string.cancel, (d, w) -> result.cancel())
                        .setOnCancelListener(d -> result.cancel())
                        .show();
                return true;
            }

            @Override
            public boolean onJsPrompt(WebView view, String url, String message, String defaultValue,
                                      final JsPromptResult result) {
                final EditText input = new EditText(MainActivity.this);
                input.setText(defaultValue == null ? "" : defaultValue);
                input.setSingleLine(true);
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(message)
                        .setView(input)
                        .setPositiveButton(R.string.ok, (d, w) -> result.confirm(input.getText().toString()))
                        .setNegativeButton(R.string.cancel, (d, w) -> result.cancel())
                        .setOnCancelListener(d -> result.cancel())
                        .show();
                return true;
            }
        });

        webView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition,
                                        String mimeType, long contentLength) {
                if (url == null || url.startsWith("blob:") || url.startsWith("data:")) {
                    Toast.makeText(MainActivity.this, R.string.download_unsupported, Toast.LENGTH_LONG).show();
                    return;
                }
                enqueueDownload(url, mimeType);
            }
        });

        findViewById(R.id.btn_connect).setOnClickListener(v -> connectManual());
        findViewById(R.id.btn_rescan).setOnClickListener(v -> startDiscovery(true));
        findViewById(R.id.btn_host).setOnClickListener(v -> startHosting());

        requestNotificationPermission();
        startDiscovery(false);
    }

    // ---------------- 本机作为主机 ----------------

    /** 把手机变成服务端：没有电脑时，两台手机之间也能互传。 */
    private void startHosting() {
        showStatus(getString(R.string.hosting), true);
        Intent svc = new Intent(this, HostService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(svc);
            } else {
                startService(svc);
            }
        } catch (Exception e) {
            showStatus(getString(R.string.host_failed), false);
            return;
        }

        new Thread(() -> {
            for (int i = 0; i < 80; i++) {
                LanServer s = HostService.SERVER;
                if (s != null && s.getPort() > 0) {
                    final String url = "http://127.0.0.1:" + s.getPort();
                    prefs().edit().putString(KEY_URL, url).apply();
                    ui.post(() -> {
                        hideStatus();
                        webView.loadUrl(url);
                        Toast.makeText(this, getString(R.string.host_started), Toast.LENGTH_LONG).show();
                    });
                    return;
                }
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    return;
                }
            }
            ui.post(() -> showStatus(getString(R.string.host_failed), false));
        }, "lanshare-waithost").start();
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            try {
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 2001);
            } catch (Exception ignored) {
            }
        }
    }

    // ---------------- 发现与加载 ----------------

    private void startDiscovery(boolean force) {
        if (discovering) return;
        discovering = true;
        showStatus(getString(R.string.searching), true);

        pool.execute(() -> {
            String found = null;
            String last = prefs().getString(KEY_URL, null);
            if (!force && last != null && Discovery.reachable(last, 1200)) {
                found = last;
            }
            if (found == null) {
                found = Discovery.find(5000);
            }
            final String url = found;
            ui.post(() -> {
                discovering = false;
                if (url != null) {
                    prefs().edit().putString(KEY_URL, url).apply();
                    hideStatus();
                    webView.loadUrl(url);
                } else {
                    showStatus(getString(R.string.not_found), false);
                }
            });
        });
    }

    private void connectManual() {
        String text = manualInput.getText().toString().trim();
        if (text.isEmpty()) {
            Toast.makeText(this, R.string.input_hint, Toast.LENGTH_SHORT).show();
            return;
        }
        if (!text.startsWith("http://") && !text.startsWith("https://")) {
            text = "http://" + text;
        }
        if (!text.matches(".*:\\d+$")) {
            text = text + ":8080";
        }
        prefs().edit().putString(KEY_URL, text).apply();
        hideStatus();
        webView.loadUrl(text);
    }

    private void showStatus(String text, boolean busy) {
        statusText.setText(text);
        progress.setVisibility(busy ? View.VISIBLE : View.INVISIBLE);
        statusPanel.setVisibility(View.VISIBLE);
    }

    private void hideStatus() {
        statusPanel.setVisibility(View.GONE);
    }

    // ---------------- 下载 ----------------

    private void enqueueDownload(String url, String mimeType) {
        try {
            String name = Uri.parse(url).getQueryParameter("n");
            if (name == null || name.trim().isEmpty()) {
                name = "lanshare_" + System.currentTimeMillis();
            }
            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
            if (mimeType != null) req.setMimeType(mimeType);
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
            req.setTitle(name);
            DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm != null) {
                dm.enqueue(req);
                Toast.makeText(this, getString(R.string.download_start) + name, Toast.LENGTH_SHORT).show();
            }
        } catch (Exception e) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
            } catch (Exception ignored) {
            }
        }
    }

    // ---------------- 其它 ----------------

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_FILE) {
            if (fileCallback == null) return;
            Uri[] results = null;
            if (resultCode == RESULT_OK && data != null) {
                ClipData clip = data.getClipData();
                if (clip != null) {
                    results = new Uri[clip.getItemCount()];
                    for (int i = 0; i < clip.getItemCount(); i++) {
                        results[i] = clip.getItemAt(i).getUri();
                    }
                } else if (data.getData() != null) {
                    results = new Uri[]{data.getData()};
                }
            }
            fileCallback.onReceiveValue(results);
            fileCallback = null;
            return;
        }
        if (requestCode == REQ_BIG) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                beginBigUpload(data.getData());
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && webView != null && webView.canGoBack()) {
            webView.goBack();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onDestroy() {
        // 退出应用时同时停止本机共享，避免后台常驻耗电
        if (isFinishing()) {
            try {
                stopService(new Intent(this, HostService.class));
            } catch (Exception ignored) {
            }
        }
        pool.shutdownNow();
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    private SharedPreferences prefs() {
        return getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 暴露给网页的桥：页面据此判断运行在 APP 内，并可使用原生直传。 */
    private static class Bridge {
        private final MainActivity act;

        Bridge(MainActivity a) {
            act = a;
        }

        @android.webkit.JavascriptInterface
        public boolean isApp() {
            return true;
        }

        @android.webkit.JavascriptInterface
        public String version() {
            return "1.1";
        }

        /** 大文件直传：走原生读取 + 分片 PUT，绕开 WebView 的 Blob 读取。 */
        @android.webkit.JavascriptInterface
        public void pickBigFile() {
            act.runOnUiThread(act::startBigPicker);
        }
    }

    // ---------------- 原生直传 ----------------

    private void startBigPicker() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, false);
            startActivityForResult(i, REQ_BIG);
        } catch (Exception e) {
            Toast.makeText(this, "无法打开文件选择器", Toast.LENGTH_SHORT).show();
        }
    }

    private String serverBase() {
        String u = webView != null ? webView.getUrl() : null;
        if (u != null && u.startsWith("http")) {
            int slash = u.indexOf('/', 8);
            return slash > 0 ? u.substring(0, slash) : u;
        }
        return prefs().getString(KEY_URL, null);
    }

    private void beginBigUpload(Uri uri) {
        final String base = serverBase();
        if (base == null) {
            Toast.makeText(this, "请先连接电脑端", Toast.LENGTH_LONG).show();
            return;
        }

        ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        bar.setIndeterminate(true);
        TextView info = new TextView(this);
        info.setPadding(48, 24, 48, 0);
        info.setText("正在准备…");
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.addView(info, new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT));
        box.addView(bar, new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 12));

        final android.app.AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("直传大文件")
                .setView(box)
                .setPositiveButton("暂停", null)
                // 取消后不会再回调 onError，这里顺手把弹窗关掉
                .setNegativeButton("取消", (d, w) -> {
                    NativeUpload.cancel();
                    d.dismiss();
                })
                .setCancelable(false)
                .create();
        dlg.show();

        // 暂停 / 继续：暂停时立刻掐断在途连接，继续时从断点接着传
        final android.widget.Button pauseBtn = dlg.getButton(android.app.AlertDialog.BUTTON_POSITIVE);
        pauseBtn.setOnClickListener(v -> {
            if (NativeUpload.isPaused()) {
                NativeUpload.resume();
                pauseBtn.setText("暂停");
            } else {
                NativeUpload.pause();
                pauseBtn.setText("继续");
            }
        });

        NativeUpload.start(this, uri, base, "安卓手机", new NativeUpload.Cb() {
            @Override
            public void onMeta(String name, long size) {
                runOnUiThread(() -> dlg.setTitle("直传 · " + name));
            }

            @Override
            public void onProgress(long done, long total, double bps) {
                runOnUiThread(() -> {
                    bar.setIndeterminate(false);
                    bar.setProgress((int) (done * 1000 / Math.max(1, total)));
                    String tail = NativeUpload.isPaused()
                            ? "· 已暂停"
                            : (bps > 1 ? "· " + human((long) bps) + "/s" : "");
                    info.setText(String.format("%s / %s  %s",
                            human(done), human(total), tail));
                });
            }

            @Override
            public void onDone() {
                runOnUiThread(() -> {
                    dlg.dismiss();
                    Toast.makeText(MainActivity.this, "上传完成", Toast.LENGTH_SHORT).show();
                    if (webView != null) webView.reload();
                });
            }

            @Override
            public void onError(String msg) {
                runOnUiThread(() -> {
                    dlg.dismiss();
                    Toast.makeText(MainActivity.this, "上传失败：" + msg, Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private static String human(long n) {
        if (n >= 1L << 30) return String.format("%.2f GB", n / 1073741824.0);
        if (n >= 1L << 20) return String.format("%.1f MB", n / 1048576.0);
        if (n >= 1L << 10) return String.format("%.0f KB", n / 1024.0);
        return n + " B";
    }
}
