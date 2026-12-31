package org.zoyigui.android

import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.util.Base64
import android.view.View
import android.widget.Toast
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import com.hoho.android.usbserial.driver.CdcAcmSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort

private const val SHIM = """<script>
(() => {
  let ctl = null;
  const bytes = s => Uint8Array.from(atob(s), c => c.charCodeAt(0));
  const text = a => { let s = ''; for (const b of a) s += String.fromCharCode(b); return btoa(s); };
  const port = {
    readable: null, writable: null,
    getInfo: () => ({ usbVendorId: 1155, usbProductId: 22314 }),
    async open() {
      this.readable = new ReadableStream({ start: c => { ctl = c; }, cancel: () => { ctl = null; } });
      const error = Usb.open();
      if (error) throw new Error(error);
      this.writable = new WritableStream({ write: a => {
        const e = Usb.write(text(new Uint8Array(a.buffer || a, a.byteOffset || 0, a.byteLength)));
        if (e) throw new Error(e);
      } });
    },
    async close() { ctl = null; Usb.close(); this.readable = this.writable = null; },
    async setSignals() {}, async forget() {},
    addEventListener() {}, removeEventListener() {}
  };
  window.__rx = s => { if (ctl) ctl.enqueue(bytes(s)); };
  window.__err = () => { if (ctl) { ctl.error(new Error('USB disconnected')); ctl = null; } };
  const serial = new EventTarget();
  serial.getPorts = async () => Usb.state() === 2 ? [port] : [];
  serial.requestPort = async () => {
    if (Usb.state() === 1) Usb.ask();
    for (let i = 0; i < 60 && Usb.state() === 1; i++) await new Promise(r => setTimeout(r, 500));
    if (Usb.state() !== 2) throw new DOMException('No port selected', 'NotFoundError');
    return port;
  };
  const click = HTMLAnchorElement.prototype.click;
  HTMLAnchorElement.prototype.click = function () {
    if (!this.download || !this.href.startsWith('blob:')) return click.call(this);
    const name = this.download;
    fetch(this.href).then(r => r.blob()).then(b => {
      const f = new FileReader();
      f.onload = () => Usb.save(name, f.result.slice(f.result.indexOf(',') + 1));
      f.readAsDataURL(b);
    });
  };
  Object.defineProperty(navigator, 'serial', { value: serial, configurable: true });
})();
</script>"""

class PanelActivity : Activity() {
    private lateinit var web: WebView
    private val usb by lazy { getSystemService(Context.USB_SERVICE) as UsbManager }
    @Volatile private var port: UsbSerialPort? = null

    private fun device(): UsbDevice? = usb.deviceList.values.firstOrNull { it.vendorId == 0x0483 }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        web = WebView(this)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
        }
        web.webChromeClient = WebChromeClient()
        web.addJavascriptInterface(Bridge(), "Usb")
        WebView.setWebContentsDebuggingEnabled(true)
        setContentView(web)
        var html = try {
            assets.open("openosc-panel.html").bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            web.loadData("openosc-panel.html bulunamadi", "text/plain", "utf-8")
            return
        }
        html = html.replace(Regex("<meta[^>]*name=[\"']?viewport[^>]*>"), "")
        html = html.replaceFirst("<head>", "<head><meta name=\"viewport\" content=\"width=1280\">" + SHIM)
        web.loadDataWithBaseURL("https://panel.local/", html, "text/html", "utf-8", null)
    }

    private var pending: ByteArray? = null

    @Suppress("DEPRECATION")
    private fun saveFile(name: String, data: ByteArray) {
        pending = data
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/octet-stream")
            .putExtra(Intent.EXTRA_TITLE, name)
        startActivityForResult(intent, 1)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, result: Int, intent: Intent?) {
        val uri = intent?.data
        val data = pending
        pending = null
        if (request != 1 || result != RESULT_OK || uri == null || data == null) return
        val message = try {
            contentResolver.openOutputStream(uri)!!.use { it.write(data) }
            "Kaydedildi"
        } catch (e: Exception) {
            "Kaydedilemedi: " + e.message
        }
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    @Suppress("DEPRECATION")
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
    }

    override fun onDestroy() {
        closePort()
        web.destroy()
        super.onDestroy()
    }

    private fun closePort() {
        val p = port
        port = null
        try { p?.close() } catch (_: Exception) {}
    }

    private fun js(code: String) = runOnUiThread { web.evaluateJavascript(code, null) }

    inner class Bridge {
        // 0: cihaz yok, 1: izin gerekli, 2: hazır
        @JavascriptInterface
        fun state(): Int {
            val d = device() ?: return 0
            return if (usb.hasPermission(d)) 2 else 1
        }

        @JavascriptInterface
        fun ask() {
            val d = device() ?: return
            val intent = Intent("org.zoyigui.android.USB").setPackage(packageName)
            usb.requestPermission(d, PendingIntent.getBroadcast(this@PanelActivity, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        }

        @JavascriptInterface
        fun open(): String {
            closePort()
            return try {
                val d = device() ?: return "USB cihazı bulunamadı"
                val connection = usb.openDevice(d) ?: return "USB açılamadı"
                val p = CdcAcmSerialDriver(d).ports[0]
                p.open(connection)
                p.setParameters(115200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
                p.dtr = true
                port = p
                Thread { read(p) }.start()
                ""
            } catch (e: Exception) {
                e.message ?: "USB hatası"
            }
        }

        private fun read(p: UsbSerialPort) {
            val buffer = ByteArray(16384)
            try {
                while (port === p) {
                    val n = p.read(buffer, 0)
                    if (n > 0) js("__rx('" + Base64.encodeToString(buffer, 0, n, Base64.NO_WRAP) + "')")
                }
            } catch (_: Exception) {
                if (port === p) js("__err()")
            }
        }

        @JavascriptInterface
        fun write(data: String): String = try {
            port!!.write(Base64.decode(data, Base64.NO_WRAP), 1000)
            ""
        } catch (e: Exception) {
            e.message ?: "Yazma hatası"
        }

        @JavascriptInterface
        fun close() = closePort()

        @JavascriptInterface
        fun save(name: String, data: String) {
            val bytes = Base64.decode(data, Base64.DEFAULT)
            runOnUiThread { saveFile(name, bytes) }
        }
    }
}
