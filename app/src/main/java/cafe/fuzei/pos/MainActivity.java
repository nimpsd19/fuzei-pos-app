package cafe.fuzei.pos;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintManager;
import android.provider.MediaStore;
import android.text.InputType;
import android.util.Base64;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;

/**
 * Fuzei POS สำหรับเครื่อง Sunmi
 * เปิดหน้า POS (Netlify) ในตัวแอป + ให้หน้าเว็บสั่งพิมพ์ลงเครื่องพิมพ์ในตัวได้โดยตรงผ่าน window.FuzeiNative
 */
public class MainActivity extends Activity {

    static final String DEFAULT_URL = "https://fuzei-pos-web.nim-arkharnthai.workers.dev/";
    static final int REQ_FILE = 11, REQ_GEO = 12, REQ_BT = 13;

    WebView web;
    final Handler ui = new Handler(Looper.getMainLooper());
    final Object printLock = new Object();

    ValueCallback<Uri[]> fileCb;
    File camFile;
    Uri camUri;
    GeolocationPermissions.Callback geoCb;
    String geoOrigin;

    SharedPreferences prefs() {
        return getSharedPreferences("fuzei", MODE_PRIVATE);
    }

    String posUrl() {
        String u = prefs().getString("url", DEFAULT_URL);
        // ย้ายจาก Netlify มา Cloudflare แล้ว ถ้ายังจำลิงก์เก่าไว้ ให้ใช้ลิงก์ใหม่แทนเอง
        if (u == null || u.contains("fuzeicafepos.netlify.app")) {
            u = DEFAULT_URL;
            prefs().edit().putString("url", u).apply();
        }
        return u;
    }

    int paperMm() {
        return prefs().getInt("paper", 80);
    }

    boolean autoCut() {
        return prefs().getBoolean("cut", true);
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        web = new WebView(this);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setGeolocationEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportZoom(false);
        s.setTextZoom(100);
        s.setUserAgentString(s.getUserAgentString() + " FuzeiPOSApp/1");
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);

        web.addJavascriptInterface(new Bridge(), "FuzeiNative");
        web.setWebViewClient(new Client());
        web.setWebChromeClient(new Chrome());

        if (savedInstanceState != null) web.restoreState(savedInstanceState);
        else web.loadUrl(posUrl());
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    @Override
    protected void onResume() {
        super.onResume();
        web.onResume();
    }

    @Override
    protected void onPause() {
        web.onPause();
        CookieManager.getInstance().flush();
        super.onPause();
    }

    @Override
    public void onBackPressed() {
        if (web.canGoBack()) {
            web.goBack();
            return;
        }
        // ส่งปุ่มย้อนกลับให้หน้าเว็บปิดหน้าต่างที่เปิดอยู่ก่อน ถ้าไม่มีอะไรเปิดอยู่ค่อยถามว่าจะออกไหม
        web.evaluateJavascript("(function(){var m=document.querySelectorAll('.modal.open,.modal.show');if(m.length){var x=m[m.length-1].querySelector('.x-btn');if(x){x.click();return 'closed';}}return 'none';})()", v -> {
            if (v != null && v.contains("closed")) return;
            new AlertDialog.Builder(this)
                    .setMessage("ออกจาก Fuzei POS ?")
                    .setPositiveButton("ออก", (d, w) -> finish())
                    .setNegativeButton("ยกเลิก", null)
                    .show();
        });
    }

    // ---------------- หน้าเว็บ ----------------
    class Client extends WebViewClient {
        @Override
        public boolean shouldOverrideUrlLoading(WebView v, String url) {
            Uri u = Uri.parse(url);
            String scheme = u.getScheme() == null ? "" : u.getScheme();
            if (scheme.equals("http") || scheme.equals("https")) {
                String host = u.getHost(), mine = Uri.parse(posUrl()).getHost();
                if (host != null && host.equalsIgnoreCase(mine)) return false; // หน้าของร้าน เปิดในแอป
                openExternal(url);
                return true;
            }
            if (scheme.equals("intent")) {
                try {
                    startActivity(Intent.parseUri(url, Intent.URI_INTENT_SCHEME));
                } catch (Exception e) {
                    toast("เปิดลิงก์ไม่ได้");
                }
                return true;
            }
            openExternal(url); // tel:, mailto:, line: ฯลฯ
            return true;
        }

        @SuppressWarnings("deprecation")
        @Override
        public void onReceivedError(WebView v, int code, String desc, String failingUrl) {
            if (failingUrl != null && failingUrl.startsWith("http") && Uri.parse(failingUrl).getHost() != null
                    && Uri.parse(failingUrl).getHost().equalsIgnoreCase(Uri.parse(posUrl()).getHost())) {
                showOffline(desc);
            }
        }
    }

    void showOffline(String why) {
        String html = "<html><head><meta name='viewport' content='width=device-width,initial-scale=1'><style>body{font-family:sans-serif;text-align:center;padding:40px 20px;color:#4a3236;background:#fdf6f0}button{font-size:18px;padding:12px 22px;margin:8px;border-radius:14px;border:0;background:#e98ca5;color:#fff}.s{background:#f3e3d3;color:#4a3236}</style></head><body>"
                + "<h2>เปิดหน้า POS ไม่ได้</h2><p>ตรวจอินเทอร์เน็ต / Wi-Fi แล้วลองใหม่</p><p style='color:#999;font-size:13px'>" + escape(why) + "<br>" + escape(posUrl()) + "</p>"
                + "<button onclick='FuzeiNative.reload()'>🔄 ลองใหม่</button><br><button class='s' onclick='FuzeiNative.openSettings()'>⚙️ ตั้งค่าแอป</button></body></html>";
        web.loadDataWithBaseURL(null, html, "text/html", "utf-8", null);
    }

    static String escape(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    void openExternal(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (ActivityNotFoundException e) {
            toast("ไม่มีแอปที่เปิดลิงก์นี้ได้");
        }
    }

    void toast(String m) {
        ui.post(() -> Toast.makeText(this, m, Toast.LENGTH_LONG).show());
    }

    // ---------------- กล้อง / เลือกรูป / ตำแหน่ง ----------------
    class Chrome extends WebChromeClient {
        @Override
        public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
            if (fileCb != null) fileCb.onReceiveValue(null);
            fileCb = cb;
            Intent cam = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
            camFile = null;
            camUri = null;
            try {
                camFile = new File(ImageProvider.dir(MainActivity.this), "cam_" + System.currentTimeMillis() + ".jpg");
                camUri = ImageProvider.uriFor(camFile);
                cam.putExtra(MediaStore.EXTRA_OUTPUT, camUri);
                cam.setClipData(ClipData.newRawUri("photo", camUri));
                cam.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception e) {
                camFile = null;
                camUri = null;
            }
            boolean hasCam = camUri != null && cam.resolveActivity(getPackageManager()) != null;
            Intent pick = new Intent(Intent.ACTION_GET_CONTENT);
            pick.addCategory(Intent.CATEGORY_OPENABLE);
            pick.setType("image/*");
            Intent go;
            if (p.isCaptureEnabled() && hasCam) {
                go = cam; // ลงเวลาเข้างาน: เปิดกล้องเลย
            } else {
                go = Intent.createChooser(pick, "เลือกรูป");
                if (hasCam) go.putExtra(Intent.EXTRA_INITIAL_INTENTS, new Intent[]{cam});
            }
            try {
                startActivityForResult(go, REQ_FILE);
            } catch (ActivityNotFoundException e) {
                fileCb.onReceiveValue(null);
                fileCb = null;
                toast("เปิดกล้อง/รูปภาพไม่ได้");
            }
            return true;
        }

        @Override
        public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback cb) {
            if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                geoCb = cb;
                geoOrigin = origin;
                requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_GEO);
            } else {
                cb.invoke(origin, true, false);
            }
        }
    }

    @Override
    protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req, result, data);
        if (req != REQ_FILE || fileCb == null) return;
        Uri[] res = null;
        if (result == RESULT_OK) {
            if (data != null && data.getData() != null) {
                res = new Uri[]{data.getData()};
            } else if (data != null && data.getClipData() != null && data.getClipData().getItemCount() > 0
                    && data.getClipData().getItemAt(0).getUri() != null && !data.getClipData().getItemAt(0).getUri().equals(camUri)) {
                res = new Uri[]{data.getClipData().getItemAt(0).getUri()};
            } else if (camFile != null && camFile.exists() && camFile.length() > 0) {
                res = new Uri[]{camUri};
            }
        }
        fileCb.onReceiveValue(res);
        fileCb = null;
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] results) {
        super.onRequestPermissionsResult(req, perms, results);
        if (req == REQ_GEO && geoCb != null) {
            boolean ok = results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED;
            geoCb.invoke(geoOrigin, ok, false);
            geoCb = null;
        }
        if (req == REQ_BT) toast("อนุญาตแล้ว กดพิมพ์อีกครั้งได้เลย");
    }

    // ---------------- พิมพ์ ----------------
    boolean needBtPermission() {
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            ui.post(() -> requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, REQ_BT));
            return true;
        }
        return false;
    }

    void printBitmapAsync(final Bitmap src, final String cbName) {
        new Thread(() -> {
            String err = null;
            try {
                if (needBtPermission()) throw new Exception("กรุณากดอนุญาตการเชื่อมต่อเครื่องพิมพ์ แล้วกดพิมพ์อีกครั้ง");
                synchronized (printLock) {
                    Bitmap b = InnerPrinter.fitWidth(src, InnerPrinter.dotsFor(paperMm()));
                    InnerPrinter.send(InnerPrinter.toEscPos(b, autoCut()));
                }
            } catch (Throwable e) {
                err = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            final String msg = err;
            ui.post(() -> {
                if (cbName != null && cbName.matches("[A-Za-z0-9_]+")) {
                    web.evaluateJavascript("window." + cbName + "&&window." + cbName + "(" + (msg == null ? "null" : JSONObject.quote(msg)) + ")", null);
                } else if (msg != null) {
                    Toast.makeText(this, "พิมพ์ไม่สำเร็จ: " + msg, Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(this, "พิมพ์แล้ว", Toast.LENGTH_SHORT).show();
                }
            });
        }).start();
    }

    /** พิมพ์หน้าเว็บทั้งหน้า (รายงาน / สลิปเงินเดือน) ผ่านระบบพิมพ์ของ Android เช่น บันทึกเป็น PDF */
    void printWebPage() {
        try {
            PrintManager pm = (PrintManager) getSystemService(PRINT_SERVICE);
            PrintDocumentAdapter a = web.createPrintDocumentAdapter("Fuzei POS");
            pm.print("Fuzei POS", a, new PrintAttributes.Builder().setMediaSize(PrintAttributes.MediaSize.ISO_A4).build());
        } catch (Exception e) {
            toast("พิมพ์ไม่ได้: " + e.getMessage());
        }
    }

    // ---------------- ตั้งค่าแอป ----------------
    void openSettings() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);

        TextView t1 = new TextView(this);
        t1.setText("ที่อยู่หน้า POS");
        box.addView(t1);
        final EditText url = new EditText(this);
        url.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        url.setText(posUrl());
        url.setSingleLine(true);
        box.addView(url, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView t2 = new TextView(this);
        t2.setText("\nกระดาษใบเสร็จ");
        box.addView(t2);
        final RadioGroup rg = new RadioGroup(this);
        rg.setOrientation(RadioGroup.HORIZONTAL);
        final RadioButton r80 = new RadioButton(this);
        r80.setText("80 มม.   ");
        r80.setId(80);
        final RadioButton r58 = new RadioButton(this);
        r58.setText("58 มม.");
        r58.setId(58);
        rg.addView(r80);
        rg.addView(r58);
        rg.check(paperMm() == 58 ? 58 : 80);
        box.addView(rg);

        final android.widget.CheckBox cut = new android.widget.CheckBox(this);
        cut.setText("ตัดกระดาษอัตโนมัติ (ถ้าเครื่องมีมีดตัด)");
        cut.setChecked(autoCut());
        box.addView(cut);

        TextView ver = new TextView(this);
        String vn = "";
        try {
            vn = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception ignored) {
        }
        ver.setText("\nFuzei POS แอป เวอร์ชัน " + vn + " · Android " + Build.VERSION.RELEASE + " · " + Build.MODEL);
        ver.setGravity(Gravity.CENTER);
        ver.setTextSize(12);
        box.addView(ver);

        new AlertDialog.Builder(this)
                .setTitle("⚙️ ตั้งค่าแอป Fuzei POS")
                .setView(box)
                .setPositiveButton("บันทึก", (d, w) -> {
                    String u = url.getText().toString().trim();
                    if (!u.startsWith("http")) u = "https://" + u;
                    boolean changed = !u.equals(posUrl());
                    prefs().edit().putString("url", u).putInt("paper", rg.getCheckedRadioButtonId() == 58 ? 58 : 80).putBoolean("cut", cut.isChecked()).apply();
                    if (changed) web.loadUrl(u);
                    toast("บันทึกแล้ว");
                })
                .setNeutralButton("🖨 ทดสอบพิมพ์", (d, w) -> {
                    prefs().edit().putInt("paper", rg.getCheckedRadioButtonId() == 58 ? 58 : 80).putBoolean("cut", cut.isChecked()).apply();
                    printBitmapAsync(InnerPrinter.testBitmap(InnerPrinter.dotsFor(paperMm()), posUrl()), null);
                })
                .setNegativeButton("ปิด", null)
                .show();
    }

    // ---------------- ให้หน้าเว็บเรียกใช้ (window.FuzeiNative) ----------------
    class Bridge {
        @JavascriptInterface
        public String info() {
            try {
                JSONObject o = new JSONObject();
                o.put("app", "FuzeiPOS");
                o.put("version", getPackageManager().getPackageInfo(getPackageName(), 0).versionName);
                o.put("paper", paperMm());
                o.put("model", Build.MODEL);
                o.put("android", Build.VERSION.RELEASE);
                return o.toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        /** dataUrl = รูปใบเสร็จ (data:image/png;base64,...) · cb = ชื่อฟังก์ชันที่จะเรียกกลับ (null = สำเร็จ, ข้อความ = ผิดพลาด) */
        @JavascriptInterface
        public void printImage(String dataUrl, String cb) {
            Bitmap b = null;
            try {
                String b64 = dataUrl.substring(dataUrl.indexOf(',') + 1);
                byte[] bytes = Base64.decode(b64, Base64.DEFAULT);
                b = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            } catch (Exception ignored) {
            }
            if (b == null) {
                final String c = cb;
                ui.post(() -> {
                    if (c != null && c.matches("[A-Za-z0-9_]+")) web.evaluateJavascript("window." + c + "&&window." + c + "('อ่านรูปใบเสร็จไม่ได้')", null);
                });
                return;
            }
            printBitmapAsync(b, cb);
        }

        @JavascriptInterface
        public void printPage() {
            ui.post(MainActivity.this::printWebPage);
        }

        @JavascriptInterface
        public void openSettings() {
            ui.post(MainActivity.this::openSettings);
        }

        @JavascriptInterface
        public void reload() {
            ui.post(() -> web.loadUrl(posUrl()));
        }
    }
}
