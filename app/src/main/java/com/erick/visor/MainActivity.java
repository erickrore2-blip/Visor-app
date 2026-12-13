package com.erick.visor;

import android.Manifest;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Matrix;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.RggbChannelVector;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import androidx.activity.ComponentActivity;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.OptIn;
import androidx.camera.camera2.interop.Camera2Interop;
import androidx.camera.camera2.interop.ExperimentalCamera2Interop;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageCapture;
import androidx.camera.core.ImageCaptureException;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.Preview;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;
import androidx.webkit.WebViewAssetLoader;

import com.google.common.util.concurrent.ListenableFuture;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends ComponentActivity {

    private WebView web;
    private PreviewView preview;
    private ProcessCameraProvider provider;
    private ImageCapture imageCapture;
    private final ExecutorService exec = Executors.newSingleThreadExecutor();

    // Últimos datos de exposición del sensor del celular
    private volatile double lastEt = -1, lastIso = -1, lastN = -1, lastWarm = -1;
    private long lastSend = 0;

    private ValueCallback<Uri[]> fileCb;
    private ActivityResultLauncher<String> camPerm;
    private ActivityResultLauncher<String> pick;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        preview = new PreviewView(this);
        preview.setImplementationMode(PreviewView.ImplementationMode.COMPATIBLE);
        preview.setScaleType(PreviewView.ScaleType.FILL_CENTER);
        preview.setVisibility(View.GONE);
        root.addView(preview, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, 1));

        web = new WebView(this);
        web.setBackgroundColor(Color.TRANSPARENT);
        root.addView(web, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);

        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return loader.shouldInterceptRequest(request.getUrl());
            }
        });

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setMediaPlaybackRequiresUserGesture(false);

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView w, ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (fileCb != null) fileCb.onReceiveValue(null);
                fileCb = cb;
                pick.launch("image/*");
                return true;
            }
        });
        web.addJavascriptInterface(new Bridge(), "Android");

        camPerm = registerForActivityResult(new ActivityResultContracts.RequestPermission(), ok -> {
            if (ok) startCam();
            else js("window.visorCamError&&visorCamError('Sin permiso para usar la cámara. Actívalo en Ajustes > Apps > Visor > Permisos.')");
        });
        pick = registerForActivityResult(new ActivityResultContracts.GetContent(), uri -> {
            if (fileCb != null) {
                fileCb.onReceiveValue(uri == null ? null : new Uri[]{uri});
                fileCb = null;
            }
        });

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                web.evaluateJavascript("window.visorBack?visorBack():false", v -> {
                    if (!"true".equals(v)) finish();
                });
            }
        });

        web.loadUrl("https://appassets.androidplatform.net/assets/index.html");
    }

    private void js(String code) {
        runOnUiThread(() -> web.evaluateJavascript(code, null));
    }

    private boolean hasCamPerm() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    private void startCam() {
        ListenableFuture<ProcessCameraProvider> f = ProcessCameraProvider.getInstance(this);
        f.addListener(() -> {
            try {
                provider = f.get();
                bind();
            } catch (Exception e) {
                js("window.visorCamError&&visorCamError('No se pudo abrir la cámara')");
            }
        }, ContextCompat.getMainExecutor(this));
    }

    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private void bind() {
        Preview.Builder pb = new Preview.Builder();
        new Camera2Interop.Extender<>(pb).setSessionCaptureCallback(new CameraCaptureSession.CaptureCallback() {
            @Override
            public void onCaptureCompleted(@NonNull CameraCaptureSession session, @NonNull CaptureRequest request, @NonNull TotalCaptureResult result) {
                Long et = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
                Integer iso = result.get(CaptureResult.SENSOR_SENSITIVITY);
                Float ap = result.get(CaptureResult.LENS_APERTURE);
                RggbChannelVector g = result.get(CaptureResult.COLOR_CORRECTION_GAINS);
                if (et != null && et > 0) lastEt = et / 1e9;
                if (iso != null && iso > 0) lastIso = iso;
                if (ap != null && ap > 0) lastN = ap;
                if (g != null && g.getRed() > 0) lastWarm = g.getBlue() / g.getRed();
            }
        });
        Preview p = pb.build();
        p.setSurfaceProvider(preview.getSurfaceProvider());

        ImageAnalysis an = new ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build();
        an.setAnalyzer(exec, img -> {
            long now = SystemClock.uptimeMillis();
            if (now - lastSend < 400) { img.close(); return; }
            lastSend = now;
            String json;
            try { json = stats(img); } catch (Exception e) { json = null; }
            img.close();
            if (json != null) js("window.visorCam&&visorCam(" + json + ")");
        });

        imageCapture = new ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .build();

        try {
            provider.unbindAll();
            provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, p, an, imageCapture);
            preview.setVisibility(View.VISIBLE);
        } catch (Exception e) {
            js("window.visorCamError&&visorCamError('No se pudo iniciar la cámara')");
        }
    }

    /** Estadísticas de brillo del cuadro (canal Y) + datos de exposición del sensor. */
    private String stats(ImageProxy img) {
        ImageProxy.PlaneProxy pl = img.getPlanes()[0];
        ByteBuffer buf = pl.getBuffer();
        int rs = pl.getRowStride(), ps = pl.getPixelStride();
        int w = img.getWidth(), h = img.getHeight();
        int[] hist = new int[256];
        long sum = 0; int n = 0;
        double cen = 0, edg = 0; int cn = 0, en = 0;
        for (int y = 0; y < h; y += 6) {
            for (int x = 0; x < w; x += 6) {
                int v = buf.get(y * rs + x * ps) & 0xFF;
                hist[v]++; sum += v; n++;
                double dx = (double) x / w - .5, dy = (double) y / h - .5;
                if (Math.abs(dx) < .2 && Math.abs(dy) < .2) { cen += v; cn++; }
                else if (Math.abs(dx) > .35 || Math.abs(dy) > .35) { edg += v; en++; }
            }
        }
        if (n == 0) return null;
        int acc = 0, p5 = 0, p95 = 255, clip = 0;
        boolean got5 = false, got95 = false;
        for (int i = 0; i < 256; i++) {
            acc += hist[i];
            if (!got5 && acc >= n * 0.05) { p5 = i; got5 = true; }
            if (!got95 && acc >= n * 0.95) { p95 = i; got95 = true; }
            if (i >= 248) clip += hist[i];
        }
        return String.format(Locale.US,
                "{\"mean\":%.4f,\"p5\":%.4f,\"p95\":%.4f,\"clipH\":%.4f,\"center\":%.4f,\"edges\":%.4f,\"t\":%.6f,\"iso\":%.1f,\"N\":%.2f,\"warm\":%.3f}",
                sum / (255.0 * n), p5 / 255.0, p95 / 255.0, clip / (double) n,
                cn > 0 ? cen / (255.0 * cn) : 0.5, en > 0 ? edg / (255.0 * en) : 0.5,
                lastEt, lastIso, lastN, lastWarm);
    }

    private class Bridge {
        @JavascriptInterface
        public void startCamera() {
            runOnUiThread(() -> {
                if (hasCamPerm()) startCam();
                else camPerm.launch(Manifest.permission.CAMERA);
            });
        }

        @JavascriptInterface
        public void stopCamera() {
            runOnUiThread(() -> {
                if (provider != null) provider.unbindAll();
                preview.setVisibility(View.GONE);
            });
        }

        /** Coloca la vista de cámara en la zona del visor (medidas en px CSS). */
        @JavascriptInterface
        public void setViewfinder(float top, float height) {
            runOnUiThread(() -> {
                float d = getResources().getDisplayMetrics().density;
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT, Math.max(1, Math.round(height * d)));
                lp.topMargin = Math.round(top * d);
                preview.setLayoutParams(lp);
            });
        }

        /** Toma una foto. purpose = "edit" o "ai". */
        @JavascriptInterface
        public void capture(String purpose) {
            runOnUiThread(() -> {
                if (imageCapture == null) {
                    js("window.visorCamError&&visorCamError('La cámara no está lista')");
                    return;
                }
                final int max = "ai".equals(purpose) ? 1280 : 2600;
                imageCapture.takePicture(exec, new ImageCapture.OnImageCapturedCallback() {
                    @Override
                    public void onCaptureSuccess(@NonNull ImageProxy image) {
                        try {
                            Bitmap b = image.toBitmap();
                            int rot = image.getImageInfo().getRotationDegrees();
                            float k = Math.min(1f, (float) max / Math.max(b.getWidth(), b.getHeight()));
                            Matrix m = new Matrix();
                            m.postScale(k, k);
                            m.postRotate(rot);
                            Bitmap out = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
                            ByteArrayOutputStream bos = new ByteArrayOutputStream();
                            out.compress(Bitmap.CompressFormat.JPEG, 90, bos);
                            String b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
                            js("window.visorCaptured&&visorCaptured('" + purpose + "','data:image/jpeg;base64," + b64 + "')");
                        } catch (Exception e) {
                            js("window.visorCamError&&visorCamError('No se pudo procesar la foto')");
                        } finally {
                            image.close();
                        }
                    }

                    @Override
                    public void onError(@NonNull ImageCaptureException e) {
                        js("window.visorCamError&&visorCamError('No se pudo tomar la foto')");
                    }
                });
            });
        }

        /** Guarda un JPG (base64) en Imágenes/Visor. */
        @JavascriptInterface
        public void saveJpeg(String b64, String name) {
            exec.execute(() -> {
                try {
                    byte[] data = Base64.decode(b64, Base64.DEFAULT);
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.Images.Media.DISPLAY_NAME, name);
                    v.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
                    v.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Visor");
                    Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
                    if (uri == null) throw new Exception("sin uri");
                    try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                        if (os == null) throw new Exception("sin salida");
                        os.write(data);
                    }
                    js("window.visorSaved&&visorSaved(true)");
                } catch (Exception e) {
                    js("window.visorSaved&&visorSaved(false)");
                }
            });
        }
    }
}
