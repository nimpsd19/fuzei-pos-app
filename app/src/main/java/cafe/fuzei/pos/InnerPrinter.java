package cafe.fuzei.pos;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Set;
import java.util.UUID;

/**
 * พิมพ์ลงเครื่องพิมพ์ในตัวของ Sunmi (T1 / T2 / T2 mini ฯลฯ)
 * Sunmi เปิดเครื่องพิมพ์ในตัวให้เป็นบลูทูธเสมือนชื่อ "InnerPrinter" (00:11:22:33:44:55) ที่จับคู่ไว้แล้วเสมอ
 * เราส่งรูปใบเสร็จเป็นคำสั่ง ESC/POS แบบ raster (GS v 0) → เต็มความกว้างหัวพิมพ์พอดี ไม่มีการย่อ
 */
public class InnerPrinter {

    static final UUID SPP = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    static final String INNER_ADDR = "00:11:22:33:44:55";

    /** ความกว้างหัวพิมพ์ (จุด): 80 มม. = 576, 58 มม. = 384 */
    public static int dotsFor(int paperMm) {
        return paperMm == 58 ? 384 : 576;
    }

    /** ย่อ/ขยายรูปให้กว้างเท่าหัวพิมพ์ */
    public static Bitmap fitWidth(Bitmap src, int dots) {
        if (src.getWidth() == dots) return src;
        int h = Math.max(1, Math.round(src.getHeight() * (dots / (float) src.getWidth())));
        return Bitmap.createScaledBitmap(src, dots, h, true);
    }

    /** แปลงรูปเป็นคำสั่ง ESC/POS: เริ่มเครื่อง → รูป (แบ่งเป็นช่วงละ 128 แถว) → ดันกระดาษ → ตัด */
    public static byte[] toEscPos(Bitmap bmp, boolean cut) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x1B);
        out.write(0x40); // ESC @ เริ่มเครื่อง
        int w = bmp.getWidth(), h = bmp.getHeight(), bw = (w + 7) / 8;
        int[] row = new int[w];
        final int BAND = 128;
        for (int y0 = 0; y0 < h; y0 += BAND) {
            int bh = Math.min(BAND, h - y0);
            out.write(0x1D);
            out.write(0x76);
            out.write(0x30);
            out.write(0x00); // GS v 0 m=0
            out.write(bw & 0xFF);
            out.write((bw >> 8) & 0xFF);
            out.write(bh & 0xFF);
            out.write((bh >> 8) & 0xFF);
            for (int y = y0; y < y0 + bh; y++) {
                bmp.getPixels(row, 0, w, 0, y, w, 1);
                for (int bx = 0; bx < bw; bx++) {
                    int b = 0;
                    for (int k = 0; k < 8; k++) {
                        int x = bx * 8 + k;
                        if (x < w && isDark(row[x])) b |= (0x80 >> k);
                    }
                    out.write(b);
                }
            }
        }
        out.write(0x1B);
        out.write(0x64);
        out.write(0x04); // ESC d 4 ดันกระดาษ 4 บรรทัด
        if (cut) {
            out.write(0x1D);
            out.write(0x56);
            out.write(0x42);
            out.write(0x00); // GS V B 0 ตัดกระดาษ (รุ่นที่ไม่มีมีดตัดจะข้ามเอง)
        }
        return out.toByteArray();
    }

    private static boolean isDark(int c) {
        int a = (c >>> 24) & 0xFF;
        if (a < 128) return false; // โปร่งใส = ขาว
        int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
        int lum = (r * 299 + g * 587 + b * 114) / 1000;
        return lum < 150;
    }

    /** ส่งข้อมูลเข้าเครื่องพิมพ์ในตัว (ทำงานในเธรดพื้นหลังเท่านั้น) */
    public static void send(byte[] data) throws Exception {
        BluetoothAdapter a = BluetoothAdapter.getDefaultAdapter();
        if (a == null) throw new Exception("เครื่องนี้ไม่มีบลูทูธ/เครื่องพิมพ์ในตัว");
        if (!a.isEnabled()) {
            boolean asked = false;
            try {
                asked = a.enable();
            } catch (SecurityException ignored) {
            }
            for (int i = 0; i < 40 && !a.isEnabled(); i++) Thread.sleep(150);
            if (!a.isEnabled()) throw new Exception(asked ? "กำลังเปิดบลูทูธ ลองกดพิมพ์อีกครั้ง" : "กรุณาเปิดบลูทูธก่อน (เครื่องพิมพ์ในตัว Sunmi ใช้บลูทูธเสมือน)");
        }
        BluetoothDevice dev = null;
        Set<BluetoothDevice> bonded = a.getBondedDevices();
        if (bonded != null) {
            for (BluetoothDevice d : bonded) {
                String name = d.getName();
                if (INNER_ADDR.equalsIgnoreCase(d.getAddress()) || (name != null && name.toLowerCase().contains("innerprinter"))) {
                    dev = d;
                    break;
                }
            }
        }
        if (dev == null) dev = a.getRemoteDevice(INNER_ADDR);
        try {
            a.cancelDiscovery();
        } catch (SecurityException ignored) {
        }
        BluetoothSocket s = null;
        try {
            s = dev.createRfcommSocketToServiceRecord(SPP);
            s.connect();
            OutputStream o = s.getOutputStream();
            final int CHUNK = 2048;
            for (int i = 0; i < data.length; i += CHUNK) {
                o.write(data, i, Math.min(CHUNK, data.length - i));
                o.flush();
            }
            // รอให้ข้อมูลส่งถึงเครื่องพิมพ์ครบก่อนปิด
            Thread.sleep(400 + Math.min(4000, data.length / 40));
        } catch (IOException e) {
            throw new Exception("ต่อเครื่องพิมพ์ในตัวไม่ได้ (InnerPrinter) – ตรวจว่าเปิดบลูทูธ และกระดาษไม่หมด");
        } finally {
            if (s != null) try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** ใบทดสอบ: วาดตัวหนังสือไทยเป็นรูปแล้วพิมพ์ */
    public static Bitmap testBitmap(int dots, String url) {
        int h = 330;
        Bitmap b = Bitmap.createBitmap(dots, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        c.drawColor(Color.WHITE);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.BLACK);
        p.setTextAlign(Paint.Align.CENTER);
        p.setTypeface(Typeface.DEFAULT_BOLD);
        p.setTextSize(40);
        c.drawText("Fuzei POS", dots / 2f, 60, p);
        p.setTypeface(Typeface.DEFAULT);
        p.setTextSize(30);
        c.drawText("ทดสอบเครื่องพิมพ์ในตัว", dots / 2f, 115, p);
        c.drawText("พิมพ์เต็มความกว้างกระดาษ", dots / 2f, 160, p);
        p.setStrokeWidth(4);
        c.drawLine(4, 190, dots - 4, 190, p);
        c.drawRect(2, 200, dots - 2, 240, p);
        p.setTextSize(22);
        c.drawText("กว้าง " + dots + " จุด", dots / 2f, 280, p);
        if (url != null) {
            p.setTextSize(18);
            c.drawText(url, dots / 2f, 315, p);
        }
        return b;
    }
}
