package com.prismtool.box;

import android.Manifest;
import android.app.Activity;
import android.app.DownloadManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.database.Cursor;
import android.provider.OpenableColumns;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.DownloadListener;
import android.webkit.URLUtil;
import android.view.View;
import android.widget.Toast;
import rikka.shizuku.Shizuku;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.util.Base64;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;

public class MainActivity extends Activity {

    private WebView webView;
    private Handler handler = new Handler(Looper.getMainLooper());
    private static final int FILE_PICK_CODE = 1001;
    private static final int STORAGE_PERM_CODE = 1002;
    private static final int EXPORT_FILE_CODE = 1003;
    private String lastPickedPath = "";
    private String pendingExportPath = "";        // SAF「另存为」待写出的私有文件路径
    private String pendingExternalFile = null;   // 外部「打开/分享」待投递给前端的文件路径
    private boolean appReady = false;             // App 页面(Go server)是否已加载就绪

    static {
        System.loadLibrary("prism");
    }

    private static native void setDataDir(String dir);
    private static native void setSignatureHash(String hash);
    private static native void setPackageName(String pkg);
    private static native void setApkPath(String path);
    private static native void GoMain();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        webView = new WebView(this);
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setDatabaseEnabled(true);
        // Reduce GPU usage: no need for smooth scrolling or animated zoom on a tool app
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        // Use software layer initially to avoid GPU compositing
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        webView.setWebChromeClient(new WebChromeClient());
        webView.addJavascriptInterface(new JSBridge(), "android");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onReceivedError(android.webkit.WebView v, android.webkit.WebResourceRequest req, android.webkit.WebResourceError err) {
                // Will be handled by the retry page's JS
            }
            @Override
            public void onPageFinished(WebView view, String url) {
                // Check if we loaded the actual app (not the loading page)
                if (url.startsWith("http://127.0.0.1:8080")) {
                    // App UI is loaded — 现在可以安全投递外部文件了
                    appReady = true;
                    deliverPendingExternalFile();
                }
            }
        });

        // 建筑市场下载:用系统 DownloadManager 存到系统下载目录,避免 WebView 丢失文件
        webView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition, String mimetype, long contentLength) {
                try {
                    String filename = guessDownloadFileName(url, contentDisposition, mimetype);
                    DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
                    req.addRequestHeader("User-Agent", userAgent);
                    req.setTitle(filename);
                    req.setDescription("Prism 建筑文件");
                    req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                    req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, filename);
                    DownloadManager dm = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
                    if (dm != null) dm.enqueue(req);
                } catch (Exception e) {
                    // 兜底:直接导航下载,至少触发网络请求
                    try { webView.loadUrl(url); } catch (Exception ignored) {}
                }
            }
        });

        setContentView(webView);
        FloatingBridge.init(this); // 供 Go JNI 后台启动应用 / 系统通知使用

        // 全屏绘制，透出 WebView 背景色
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            getWindow().setDecorFitsSystemWindows(false);
        } else {
            getWindow().setFlags(
                    android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            );
        }
        getWindow().setStatusBarColor(android.graphics.Color.TRANSPARENT);

        // Background service to keep alive
        startService(new Intent(this, KeepService.class));

        // Auto-request permissions on first run
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1003);
            }
        }
        // Verify APK signature before starting
        String sigHash = getApkSignatureHash();
        setSignatureHash(sigHash != null ? sigHash : "");
        String pkgName = getPackageName();
        setPackageName(pkgName != null ? pkgName : "");
        // 传 APK 路径给 Go，Go 直接读签名证书校验（不信任 Java 上报值）
        try {
            setApkPath(getPackageCodePath());
        } catch (Exception ignored) {}

        // Write device info to file for Go backend
        try {
            String info = android.os.Build.BRAND + " " + android.os.Build.MODEL + " Android " + android.os.Build.VERSION.RELEASE;
            java.io.FileWriter fw = new java.io.FileWriter(new java.io.File(getFilesDir(), "device_model"));
            fw.write(info);
            fw.close();
        } catch (Exception ignored) {}

        // Start Go backend with data directory
        String dataDir = getFilesDir().getAbsolutePath();
        new Thread(() -> {
            setDataDir(dataDir);
            GoMain();
        }).start();

        // Show loading page that retries until Go server is ready
        // 简化版：Logo 淡入 → 标题打字机 → 副标题淡入，服务就绪后立即跳转
        String retryPage = "<!DOCTYPE html><html lang='zh-CN'><head><meta charset='UTF-8'><meta name='viewport' content='width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no'>" +
            "<style>*{margin:0;padding:0;box-sizing:border-box}" +
            "body{font-family:'Nunito','Noto Sans SC','PingFang SC','system-ui',sans-serif;background:#0f1720;color:#e2e8f0;display:flex;align-items:center;justify-content:center;height:100vh;flex-direction:column;overflow:hidden}" +
            ".wrap{text-align:center}" +
            ".logo{margin-bottom:16px;opacity:0;animation:fadeIn .6s ease-out forwards}" +
            ".logo img{width:128px;height:128px;display:block;margin:0 auto}" +
            "#title{font-size:22px;font-weight:900;letter-spacing:-.3px;color:#e2e8f0;height:30px;line-height:30px;margin-bottom:4px}" +
            "#title::after{content:'|';animation:blink .7s step-end infinite;margin-left:2px;color:#d48a0e}" +
            "@keyframes blink{0%,100%{opacity:1}50%{opacity:0}}" +
            ".sub{font-size:10px;color:#475569;opacity:0}" +
            ".sub.show{opacity:1;transition:opacity .5s ease}" +
            "@keyframes fadeIn{from{opacity:0;transform:translateY(6px)}to{opacity:1;transform:translateY(0)}}" +
            "</style></head><body><div class='wrap'>" +
            "<div class='logo'><img src='logo.png' alt='logo' style='width:128px;height:128px'></div>" +
            "<div id='title'></div>" +
            "<p class='sub' id='sub'>developed by adb_lanlu</p>" +
            "</div>" +
            "<script>" +
            "var txt='Prism 工具箱';var i=0;var el=document.getElementById('title');" +
            "function type(){" +
            "  if(i<txt.length){el.textContent+=txt[i];i++;setTimeout(type,80)}" +
            "  else{document.getElementById('sub').classList.add('show')}" +
            "}" +
            "setTimeout(type,80);" +
            "var n=0;var startTime=Date.now();" +
            "function tryLoad(){" +
            "  n++;var x=new XMLHttpRequest();x.timeout=2000;" +
            "  x.onload=function(){if(x.status===200||x.status===404){" +
            "    var elapsed=Date.now()-startTime;" +
            "    var minShow=2500;" +
            "    if(elapsed<minShow){setTimeout(function(){location.href='http://127.0.0.1:8080/'},minShow-elapsed)}" +
            "    else{location.href='http://127.0.0.1:8080/'}" +
            "  }};" +
            "  x.onerror=function(){setTimeout(tryLoad,Math.min(n*300,2000))};" +
            "  x.ontimeout=function(){setTimeout(tryLoad,300)};" +
            "  x.open('GET','http://127.0.0.1:8080/',true);x.send()}" +
            "setTimeout(tryLoad,80);" +
            "</script></body></html>";
        webView.loadDataWithBaseURL("file:///android_asset/", retryPage, "text/html", "UTF-8", null);

        // 处理外部「打开方式 / 分享到」传入的文件（启动时）
        handleExternalIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        // singleTask 模式下，App 已运行时外部文件走这里
        handleExternalIntent(intent);
    }

    // 接收外部应用的「打开 / 分享」intent，复制文件到 App 私有目录并投递给前端
    private void handleExternalIntent(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (action == null) return;
        Uri uri = null;
        if (Intent.ACTION_VIEW.equals(action)) {
            // 文件管理器「打开方式」：文件在 data 里
            uri = intent.getData();
        } else if (Intent.ACTION_SEND.equals(action)) {
            // 分享单个文件：流在 EXTRA_STREAM
            uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            // 分享多个文件：取第一个
            java.util.ArrayList<Uri> uris = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (uris != null && !uris.isEmpty()) uri = uris.get(0);
        }
        if (uri == null) return;
        String path = copyFileFromUri(uri);
        if (path == null || path.isEmpty()) {
            path = uri.toString();
        }
        // 仅接收本 App 支持的建筑/MIDI/插件ZIP 文件；其它类型忽略，避免拦截无关分享
        if (!isSupportedExternalFile(path)) return;
        pendingExternalFile = path;
        deliverPendingExternalFile();
    }

    // 页面就绪后将待处理的外部文件投递给前端 JS；未就绪则等 onPageFinished
    private void deliverPendingExternalFile() {
        if (pendingExternalFile == null || !appReady || webView == null) return;
        final String path = pendingExternalFile;
        pendingExternalFile = null;
        String escaped = path.replace("\\", "\\\\").replace("'", "\\'");
        handler.post(() -> webView.evaluateJavascript(
            "window.__onExternalFile__('" + escaped + "')", null));
    }

    // 本 App 支持的外部文件扩展名（建筑 / MIDI / 插件 ZIP）
    private boolean isSupportedExternalFile(String path) {
        if (path == null) return false;
        String lower = path.toLowerCase();
        return lower.endsWith(".mcstructure")
            || lower.endsWith(".schematic")
            || lower.endsWith(".schem")
            || lower.endsWith(".mcworld")
            || lower.endsWith(".bdx")
            || lower.endsWith(".mid")
            || lower.endsWith(".midi")
            || lower.endsWith(".mmu")
            || lower.endsWith(".zip");
    }

    public class JSBridge {
        @JavascriptInterface
        public void pickFile(String type) {
            // ACTION_GET_CONTENT + createChooser：底部弹出「选择文件来源」面板，
            // 列出文件/相册/下载/云盘等所有能提供该类型文件的 App，供用户挑选
            Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            if ("building".equals(type)) {
                // .mcstructure .schematic .bdx .mcworld
                intent.setType("*/*");
                intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                    "application/octet-stream", "application/x-nbt", "*/*"
                });
            } else if ("image".equals(type)) {
                intent.setType("image/*");
            } else if ("media".equals(type)) {
                intent.setType("*/*");
                intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                    "application/octet-stream", "audio/*", "*/*"
                });
            } else {
                intent.setType("*/*");
            }
            Intent chooser = Intent.createChooser(intent, "选择文件来源");
            startActivityForResult(chooser, FILE_PICK_CODE);
        }

        @JavascriptInterface
        public void toast(String msg) {
            handler.post(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show());
        }

        // SAF「另存为」：把私有目录文件直接导出到用户选择的位置（不经过 Download 镜像）。
        @JavascriptInterface
        public void exportFile(String srcPath, String suggestedName) {
            if (srcPath == null || srcPath.isEmpty()) {
                handler.post(() -> Toast.makeText(MainActivity.this, "导出源路径为空", Toast.LENGTH_SHORT).show());
                return;
            }
            pendingExportPath = srcPath;
            String name = suggestedName;
            if (name == null || name.isEmpty()) name = "export.zip";
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_TITLE, name);
            try {
                startActivityForResult(intent, EXPORT_FILE_CODE);
            } catch (Exception e) {
                handler.post(() -> Toast.makeText(MainActivity.this, "无法打开保存面板", Toast.LENGTH_SHORT).show());
            }
        }


        @JavascriptInterface
        public void notifyFocus(String title, String msg) {
            KeepService.postFocusNotification(title, msg != null ? msg : "");
        }

        @JavascriptInterface
        public int getStatusBarHeight() {
            int resId = getResources().getIdentifier("status_bar_height", "dimen", "android");
            if (resId > 0) return getResources().getDimensionPixelSize(resId);
            // 兜底：按屏幕密度估算 25dp
            return (int) (25 * getResources().getDisplayMetrics().density);
        }

        @JavascriptInterface
        public void setLightStatusBar(boolean light) {
            handler.post(() -> {
                int flags = getWindow().getDecorView().getSystemUiVisibility();
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    if (light) {
                        flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                    } else {
                        flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                    }
                    getWindow().getDecorView().setSystemUiVisibility(flags);
                }
            });
        }

        @JavascriptInterface
        public void setStatusBarColor(String color) {
            handler.post(() -> {
                try {
                    int c = android.graphics.Color.parseColor(color);
                    getWindow().setStatusBarColor(c);
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void openExternal(String url) {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        }

        @JavascriptInterface
        public void launchApp(String pkg) {
            FloatingBridge.launchApp(pkg);
        }

        @JavascriptInterface
        public String getLastPickedPath() {
            return lastPickedPath;
        }

        @JavascriptInterface
        public void setEnv(String key, String val) {
            // Pass data dir to JS so it knows where Go stores files
        }

        @JavascriptInterface
        public String getDataDir() {
            return getFilesDir().getAbsolutePath();
        }

        @JavascriptInterface
        public String readFileAsBase64(String path) {
            try {
                InputStream in;
                if (path.startsWith("content://")) {
                    in = getContentResolver().openInputStream(Uri.parse(path));
                } else {
                    in = new FileInputStream(path);
                }
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] tmp = new byte[8192];
                int n;
                while ((n = in.read(tmp)) > 0) {
                    buf.write(tmp, 0, n);
                }
                in.close();
                byte[] data = buf.toByteArray();
                // 检测图片格式
                String mime = "image/jpeg";
                if (data.length > 2) {
                    if (data[0] == (byte)0xFF && data[1] == (byte)0xD8) mime = "image/jpeg";
                    else if (data[0] == (byte)0x89 && data[1] == (byte)0x50) mime = "image/png";
                    else if (data[0] == (byte)0x47 && data[1] == (byte)0x49) mime = "image/gif";
                    else if (data[0] == (byte)0x52 && data[1] == (byte)0x49) mime = "image/webp";
                    else if (data[0] == (byte)0x42 && data[1] == (byte)0x4D) mime = "image/bmp";
                }
                String b64 = Base64.getEncoder().encodeToString(data);
                return "data:" + mime + ";base64," + b64;
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public boolean checkStoragePermission() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                // Android 9 及以下（API < 29）：写公共目录需要 READ + WRITE 同时授予
                return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                            == PackageManager.PERMISSION_GRANTED
                        && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                            == PackageManager.PERMISSION_GRANTED;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                return Environment.isExternalStorageManager();
            }
            // Android 10 需要检查 READ_EXTERNAL_STORAGE
            return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED;
        }

        @JavascriptInterface
        public void requestStoragePermission() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                // Android 9 及以下：同时申请 READ + WRITE
                requestPermissions(
                    new String[]{Manifest.permission.READ_EXTERNAL_STORAGE,
                                 Manifest.permission.WRITE_EXTERNAL_STORAGE},
                    STORAGE_PERM_CODE
                );
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                intent.setData(Uri.parse("package:" + getPackageName()));
                startActivityForResult(intent, STORAGE_PERM_CODE);
            } else {
                // Android 10 用普通权限请求
                requestPermissions(
                    new String[]{Manifest.permission.READ_EXTERNAL_STORAGE},
                    STORAGE_PERM_CODE
                );
            }
        }

        // 打开/关闭 连接状态悬浮窗（顶部按钮）
        @JavascriptInterface
        public void toggleFloatingWindow() {
            if (!Settings.canDrawOverlays(MainActivity.this)) {
                Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
                return;
            }
            Intent s = new Intent(MainActivity.this, FloatingWindowService.class);
            s.putExtra("toggle", "status");
            startService(s);
        }

        // 打开/关闭 钢琴悬浮窗（音乐页按钮）
        @JavascriptInterface
        public void togglePianoWindow() {
            if (!Settings.canDrawOverlays(MainActivity.this)) {
                Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
                return;
            }
            Intent s = new Intent(MainActivity.this, FloatingWindowService.class);
            s.putExtra("toggle", "piano");
            startService(s);
        }

        // 打开/关闭 画板悬浮窗（画板页按钮）
        @JavascriptInterface
        public void toggleDrawWindow() {
            if (!Settings.canDrawOverlays(MainActivity.this)) {
                Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
                return;
            }
            Intent s = new Intent(MainActivity.this, FloatingWindowService.class);
            s.putExtra("toggle", "draw");
            startService(s);
        }

    }

    // 把私有文件写到用户选择的 SAF 目标 Uri（另存为）。
    private boolean writeFileToUri(String srcPath, Uri destUri) {
        if (srcPath == null || srcPath.isEmpty()) return false;
        try (java.io.InputStream in = new java.io.FileInputStream(srcPath);
             java.io.OutputStream out = getContentResolver().openOutputStream(destUri, "w")) {
            if (out == null) return false;
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private String copyFileFromUri(Uri uri) {
        try {
            // 获取真实文件名
            String name = null;
            try (Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (idx >= 0) name = cursor.getString(idx);
                }
            } catch (Exception e) { /* fallback */ }
            if (name == null || name.isEmpty()) {
                name = "imported_" + System.currentTimeMillis();
                String ext = guessExtension(uri);
                name += ext;
            }
            File outFile = new File(getFilesDir(), name);

            try (InputStream in = getContentResolver().openInputStream(uri);
                 FileOutputStream out = new FileOutputStream(outFile)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
            }
            outFile.setReadable(true);
            return outFile.getAbsolutePath();
        } catch (Exception e) {
            return "";
        }
    }

    private String getApkSignatureHash() {
        try {
            PackageInfo info = getPackageManager().getPackageInfo(
                getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES
            );
            if (info.signingInfo != null && info.signingInfo.getApkContentsSigners() != null
                && info.signingInfo.getApkContentsSigners().length > 0) {
                Signature sig = info.signingInfo.getApkContentsSigners()[0];
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                byte[] hash = md.digest(sig.toByteArray());
                StringBuilder hex = new StringBuilder();
                for (byte b : hash) {
                    hex.append(String.format("%02x", b));
                }
                return hex.toString();
            }
        } catch (Exception e) {
            // silently fail - signature check will report as unavailable
        }
        return null;
    }

    private String guessExtension(Uri uri) {
        String name = uri.getLastPathSegment();
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        if (dot >= 0) return name.substring(dot);
        return "";
    }

    // 从 Content-Disposition/URL 推断下载文件名,保证有扩展名,便于识别
    private String guessDownloadFileName(String url, String contentDisposition, String mimetype) {
        String fname = URLUtil.guessFileName(url, contentDisposition == null ? "" : contentDisposition, mimetype);
        if (fname == null) fname = "";
        fname = fname.trim();
        if (fname.isEmpty() || fname.equalsIgnoreCase("download")) {
            try {
                String last = url.substring(url.lastIndexOf('/') + 1);
                if (!last.isEmpty()) fname = last;
            } catch (Exception ignored) {}
        }
        // 去掉非法字符,保留扩展名
        fname = fname.replaceAll("[\\\\/:*?\"<>|\\s]", "_");
        if (!fname.contains(".")) fname = fname + ".mcstructure";
        if (fname.length() > 100) fname = fname.substring(fname.length() - 100);
        return fname;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == FILE_PICK_CODE && resultCode == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            String realPath = copyFileFromUri(uri);
            // 如果 copyFileFromUri 失败，用 content:// URI 兜底
            if (realPath.isEmpty()) {
                realPath = uri.toString();
            }
            lastPickedPath = realPath;
            String escaped = realPath.replace("\\", "\\\\").replace("'", "\\'");
            handler.post(() -> webView.evaluateJavascript(
                "window.__onFilePicked__('" + escaped + "')", null));
        } else if (requestCode == FILE_PICK_CODE && resultCode == RESULT_CANCELED) {
            // 用户取消选择：回调空串，让 JS 侧 promise 尽快结束（无需超时兜底）
            handler.post(() -> webView.evaluateJavascript(
                "window.__onFilePicked__('')", null));
        } else if (requestCode == EXPORT_FILE_CODE && resultCode == RESULT_OK && data != null && data.getData() != null) {
            boolean ok = writeFileToUri(pendingExportPath, data.getData());
            boolean finalOk = ok;
            handler.post(() -> webView.evaluateJavascript(
                "window.__onExportResult__(" + finalOk + ")", null));
            handler.post(() -> Toast.makeText(MainActivity.this, finalOk ? "导出成功" : "导出失败", Toast.LENGTH_SHORT).show());
        } else if (requestCode == STORAGE_PERM_CODE) {
            // 从系统设置页返回后通知 JS
            boolean granted = new JSBridge().checkStoragePermission();
            handler.post(() -> webView.evaluateJavascript(
                "window.__onStoragePermissionResult__(" + granted + ")", null));
        }
    }

    @Override
    public void onBackPressed() {
        webView.evaluateJavascript("window.__onBackPressed__()", val -> {
            if ("false".equals(val) || "null".equals(val) || "\"\"".equals(val)) {
                super.onBackPressed();
            }
        });
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == STORAGE_PERM_CODE && grantResults.length > 0) {
            boolean granted = grantResults[0] == PackageManager.PERMISSION_GRANTED;
            handler.post(() -> webView.evaluateJavascript(
                "window.__onStoragePermissionResult__(" + granted + ")", null));
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (webView != null) webView.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) webView.onResume();
        // 自动尝试申请 Shizuku(ADB) 权限：Shizuku 运行中且未授权时弹系统授权框
        try {
            if (Shizuku.pingBinder() && Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Shizuku.requestPermission(FloatingBridge.SHIZUKU_REQ_CODE);
            }
        } catch (Throwable ignore) {}
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (webView != null) webView.destroy();
    }
}
