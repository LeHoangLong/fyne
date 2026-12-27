package org.golang.app;

import android.app.Activity;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;
import android.util.Size;
import android.view.Surface;
import android.view.TextureView;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.multi.qrcode.QRCodeMultiReader;

import java.io.File;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A persistent Camera2 controller. The camera is opened once and kept open so
 * the user can take multiple pictures without the camera being released between
 * shots. A live preview is rendered to a TextureView supplied by the activity.
 *
 * Each {@link #takePicture()} runs an AF/AE precapture sequence and captures a
 * higher resolution JPEG, saves it to the media store and reports the resulting
 * content:// URI through the {@link Callback}.
 *
 * When {@code scanEnabled} is true the preview session also receives low
 * resolution YUV frames which are decoded with ZXing core on a background
 * thread. Each newly seen QR payload is reported through {@link Callback#onScan(String)}.
 */
public class CameraController {

    public interface Callback {
        void onPhoto(String uri);

        void onScan(String payload);

        void onScanUnavailable();
    }

    /** Analysis frames are decoded at most this often. */
    private static final long SCAN_INTERVAL_MS = 100;

    /** Map of hints used by the QR decoder. */
    private static final Map<DecodeHintType, Object> SCAN_HINTS;

    static {
        Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
        hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        hints.put(DecodeHintType.POSSIBLE_FORMATS, Collections.singletonList(BarcodeFormat.QR_CODE));
        SCAN_HINTS = Collections.unmodifiableMap(hints);
    }

    private final Activity activity;
    private final Callback callback;
    private final TextureView textureView;
    private boolean scanEnabled;

    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private ImageReader imageReader;
    private ImageReader analysisReader;
    private HandlerThread backgroundThread;
    private Handler backgroundHandler;
    private String cameraId;
    private Size previewSize;
    private Surface previewSurface;
    private Surface analysisSurface;

    private boolean hasFlash;
    private int sensorOrientation;
    private int lensFacing = -1;

    private final AtomicBoolean stillInFlight = new AtomicBoolean(false);
    private final AtomicBoolean scanDecoding = new AtomicBoolean(false);
    private ExecutorService scanExecutor;
    private volatile long lastScanTimeMs;
    private final Set<String> scanPayloads = ConcurrentHashMap.newKeySet();

    private final TextureView.SurfaceTextureListener surfaceListener = new TextureView.SurfaceTextureListener() {
        @Override
        public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
            Log.i("Fyne", "surface available " + width + "x" + height + ", opening camera");
            openCamera();
        }

        @Override
        public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
        }

        @Override
        public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
            return true;
        }

        @Override
        public void onSurfaceTextureUpdated(SurfaceTexture surface) {
        }
    };

    public CameraController(Activity activity, TextureView textureView, Callback callback, boolean scanEnabled) {
        this.activity = activity;
        this.textureView = textureView;
        this.callback = callback;
        this.scanEnabled = scanEnabled;
    }

    /** Opens the camera session; the preview appears once the TextureView surface is ready. */
    public void open() {
        Log.i("Fyne", "controller open: texture available=" + textureView.isAvailable());
        startBackgroundThread();
        if (textureView.isAvailable()) {
            openCamera();
        } else {
            textureView.setSurfaceTextureListener(surfaceListener);
        }
    }

    /** Releases the camera and background thread. Safe to call multiple times. */
    public void close() {
        if (captureSession != null) {
            captureSession.close();
            captureSession = null;
        }
        if (cameraDevice != null) {
            cameraDevice.close();
            cameraDevice = null;
        }
        if (imageReader != null) {
            imageReader.close();
            imageReader = null;
        }
        closeAnalysisReader();
        textureView.setSurfaceTextureListener(null);
        stopBackgroundThread();
        stillInFlight.set(false);
        scanPayloads.clear();
    }

    private void closeAnalysisReader() {
        scanEnabled = false;
        scanDecoding.set(false);
        if (analysisReader != null) {
            try {
                analysisReader.close();
            } catch (Exception e) {
                Log.e("Fyne", "close analysis reader failed", e);
            }
            analysisReader = null;
        }
        analysisSurface = null;
        if (scanExecutor != null) {
            scanExecutor.shutdownNow();
            scanExecutor = null;
        }
    }

    /**
     * Captures a single photo. Runs an AF/AE precapture pass first so the still
     * is focused, then captures on the higher resolution JPEG reader.
     */
    public void takePicture() {
        if (cameraDevice == null || captureSession == null || imageReader == null) {
            Log.e("Fyne", "takePicture called before the camera is ready");
            return;
        }
        if (!stillInFlight.compareAndSet(false, true)) {
            Log.i("Fyne", "takePicture ignored: capture already in flight");
            return;
        }
        try {
            CaptureRequest.Builder precapture = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            precapture.addTarget(previewSurface);
            if (analysisSurface != null) {
                precapture.addTarget(analysisSurface);
            }
            precapture.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            precapture.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
            precapture.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            precapture.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                    CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START);

            final AtomicBoolean stillSubmitted = new AtomicBoolean(false);
            final Runnable submitFallback = new Runnable() {
                @Override
                public void run() {
                    if (stillSubmitted.compareAndSet(false, true)) {
                        submitStillCapture();
                    }
                }
            };
            // If the device never reports AF lock, fall back to capturing anyway.
            backgroundHandler.postDelayed(submitFallback, 800);

            captureSession.capture(precapture.build(), new CameraCaptureSession.CaptureCallback() {
                @Override
                public void onCaptureCompleted(CameraCaptureSession session, CaptureRequest request, TotalCaptureResult result) {
                    Integer afState = result.get(CaptureResult.CONTROL_AF_STATE);
                    boolean afSettled = afState != null
                            && (afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
                            || afState == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED);
                    if (afSettled) {
                        backgroundHandler.removeCallbacks(submitFallback);
                        if (stillSubmitted.compareAndSet(false, true)) {
                            submitStillCapture();
                        }
                    }
                }

                @Override
                public void onCaptureFailed(CameraCaptureSession session, CaptureRequest request, CaptureFailure failure) {
                    Log.e("Fyne", "precapture failed: " + failure.getReason());
                    backgroundHandler.removeCallbacks(submitFallback);
                    if (stillSubmitted.compareAndSet(false, true)) {
                        submitStillCapture();
                    }
                }
            }, backgroundHandler);
        } catch (Exception e) {
            stillInFlight.set(false);
            Log.e("Fyne", "takePicture failed", e);
        }
    }

    private void submitStillCapture() {
        try {
            if (cameraDevice == null || captureSession == null || imageReader == null) {
                stillInFlight.set(false);
                return;
            }
            final CaptureRequest.Builder builder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            builder.addTarget(imageReader.getSurface());
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            if (hasFlash) {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH);
            }
            builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation());
            captureSession.capture(builder.build(), new CameraCaptureSession.CaptureCallback() {
                @Override
                public void onCaptureCompleted(CameraCaptureSession session, CaptureRequest request, TotalCaptureResult result) {
                    resumeContinuousFocus();
                    stillInFlight.set(false);
                }

                @Override
                public void onCaptureFailed(CameraCaptureSession session, CaptureRequest request, CaptureFailure failure) {
                    Log.e("Fyne", "still capture failed: " + failure.getReason());
                    resumeContinuousFocus();
                    stillInFlight.set(false);
                }
            }, backgroundHandler);
        } catch (Exception e) {
            stillInFlight.set(false);
            Log.e("Fyne", "submitStillCapture failed", e);
        }
    }

    /** Clears the AF trigger so continuous AF resumes after a still capture. */
    private void resumeContinuousFocus() {
        try {
            if (cameraDevice == null || captureSession == null) {
                return;
            }
            CaptureRequest.Builder builder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            builder.addTarget(previewSurface);
            if (analysisSurface != null) {
                builder.addTarget(analysisSurface);
            }
            builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
            captureSession.capture(builder.build(), null, backgroundHandler);
        } catch (Exception e) {
            Log.e("Fyne", "resumeContinuousFocus failed", e);
        }
    }

    private int jpegOrientation() {
        try {
            int rotation = activity.getWindowManager().getDefaultDisplay().getRotation();
            int degrees;
            switch (rotation) {
                case Surface.ROTATION_90:
                    degrees = 90;
                    break;
                case Surface.ROTATION_180:
                    degrees = 180;
                    break;
                case Surface.ROTATION_270:
                    degrees = 270;
                    break;
                default:
                    degrees = 0;
                    break;
            }
            if (lensFacing == CameraCharacteristics.LENS_FACING_FRONT) {
                return (sensorOrientation + degrees) % 360;
            }
            return (sensorOrientation - degrees + 360) % 360;
        } catch (Exception e) {
            return 90;
        }
    }

    private void startBackgroundThread() {
        backgroundThread = new HandlerThread("FyneCamera");
        backgroundThread.start();
        backgroundHandler = new Handler(backgroundThread.getLooper());
    }

    private void stopBackgroundThread() {
        if (backgroundThread == null) {
            return;
        }
        backgroundThread.quitSafely();
        try {
            backgroundThread.join();
        } catch (InterruptedException e) {
            Log.e("Fyne", "thread interrupted", e);
        }
        backgroundThread = null;
        backgroundHandler = null;
    }

    private void openCamera() {
        if (activity.checkSelfPermission("android.permission.CAMERA") != PackageManager.PERMISSION_GRANTED) {
            Log.e("Fyne", "CAMERA permission not granted");
            callback.onPhoto("");
            return;
        }
        try {
            CameraManager manager = (CameraManager) activity.getSystemService(Activity.CAMERA_SERVICE);
            cameraId = selectCamera(manager);
            CameraCharacteristics characteristics = manager.getCameraCharacteristics(cameraId);
            StreamConfigurationMap map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            previewSize = chooseSize(map.getOutputSizes(SurfaceTexture.class));
            Size captureSize = chooseCaptureSize(map.getOutputSizes(ImageFormat.JPEG), previewSize);
            Size analysisSize = scanEnabled ? chooseAnalysisSize(map.getOutputSizes(ImageFormat.YUV_420_888), previewSize) : null;

            Boolean flash = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
            hasFlash = flash != null && flash;
            Integer orientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = orientation != null ? orientation : 0;
            Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
            lensFacing = facing != null ? facing : -1;

            Log.i("Fyne", "openCamera: id=" + cameraId + " previewSize=" + previewSize
                    + " captureSize=" + captureSize + " analysisSize=" + analysisSize
                    + " scanEnabled=" + scanEnabled + " hasFlash=" + hasFlash);

            imageReader = ImageReader.newInstance(captureSize.getWidth(), captureSize.getHeight(),
                    ImageFormat.JPEG, 2);
            imageReader.setOnImageAvailableListener(imageListener, backgroundHandler);

            if (scanEnabled) {
                if (analysisSize != null) {
                    analysisReader = ImageReader.newInstance(analysisSize.getWidth(), analysisSize.getHeight(),
                            ImageFormat.YUV_420_888, 2);
                    analysisReader.setOnImageAvailableListener(analysisListener, backgroundHandler);
                    analysisSurface = analysisReader.getSurface();
                    scanExecutor = Executors.newSingleThreadExecutor();
                } else {
                    Log.e("Fyne", "no suitable YUV analysis size; live QR scanning disabled");
                    scanEnabled = false;
                    callback.onScanUnavailable();
                }
            }

            SurfaceTexture texture = textureView.getSurfaceTexture();
            texture.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            previewSurface = new Surface(texture);

            manager.openCamera(cameraId, stateCallback, backgroundHandler);
        } catch (Exception e) {
            Log.e("Fyne", "openCamera failed", e);
            callback.onPhoto("");
        }
    }

    private final CameraDevice.StateCallback stateCallback = new CameraDevice.StateCallback() {
        @Override
        public void onOpened(CameraDevice device) {
            Log.i("Fyne", "camera opened: " + device.getId());
            cameraDevice = device;
            createPreviewSession();
        }

        @Override
        public void onDisconnected(CameraDevice device) {
            Log.e("Fyne", "camera disconnected: " + device.getId());
            device.close();
            cameraDevice = null;
        }

        @Override
        public void onError(CameraDevice device, int error) {
            Log.e("Fyne", "camera error " + error + " on " + device.getId());
            device.close();
            cameraDevice = null;
            callback.onPhoto("");
        }
    };

    private void createPreviewSession() {
        try {
            CaptureRequest.Builder builder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            builder.addTarget(previewSurface);
            // Keep the sensor focused while previewing; still captures reuse this mode.
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            List<Surface> targets = new ArrayList<>();
            targets.add(previewSurface);
            targets.add(imageReader.getSurface());
            if (analysisSurface != null) {
                builder.addTarget(analysisSurface);
                targets.add(analysisSurface);
            }

            cameraDevice.createCaptureSession(targets, new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession session) {
                    captureSession = session;
                    Log.i("Fyne", "preview session configured (scanning=" + (analysisSurface != null) + ")");
                    try {
                        session.setRepeatingRequest(builder.build(), null, backgroundHandler);
                        Log.i("Fyne", "repeating preview request active");
                    } catch (Exception e) {
                        Log.e("Fyne", "setRepeatingRequest failed", e);
                    }
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession session) {
                    Log.e("Fyne", "preview configuration failed");
                    if (analysisSurface != null) {
                        // Some devices cannot combine preview + JPEG + YUV; retry without live scanning.
                        Log.i("Fyne", "retrying preview session without live QR scanner");
                        closeAnalysisReader();
                        callback.onScanUnavailable();
                        createPreviewSession();
                    }
                }
            }, backgroundHandler);
        } catch (Exception e) {
            Log.e("Fyne", "createPreviewSession failed", e);
        }
    }

    private final ImageReader.OnImageAvailableListener imageListener = new ImageReader.OnImageAvailableListener() {
        @Override
        public void onImageAvailable(ImageReader reader) {
            Image image = reader.acquireLatestImage();
            if (image != null) {
                handleImage(image);
            }
            stillInFlight.set(false);
        }
    };

    private final ImageReader.OnImageAvailableListener analysisListener = new ImageReader.OnImageAvailableListener() {
        @Override
        public void onImageAvailable(ImageReader reader) {
            Image image = reader.acquireLatestImage();
            if (image == null) {
                return;
            }
            try {
                if (!scanEnabled || scanExecutor == null) {
                    return;
                }
                long now = SystemClock.elapsedRealtime();
                if (now - lastScanTimeMs < SCAN_INTERVAL_MS) {
                    return;
                }
                if (!scanDecoding.compareAndSet(false, true)) {
                    return;
                }
                Image.Plane[] planes = image.getPlanes();
                if (planes.length == 0) {
                    scanDecoding.set(false);
                    return;
                }
                Image.Plane yPlane = planes[0];
                ByteBuffer buffer = yPlane.getBuffer();
                int width = image.getWidth();
                int height = image.getHeight();
                int rowStride = yPlane.getRowStride();
                int dataWidth = rowStride > 0 ? rowStride : width;
                final byte[] yuv = new byte[dataWidth * height];
                buffer.rewind();
                int length = Math.min(buffer.remaining(), yuv.length);
                buffer.get(yuv, 0, length);
                final int frameWidth = width;
                final int frameHeight = height;
                final int frameDataWidth = dataWidth;
                lastScanTimeMs = now;
                try {
                    scanExecutor.execute(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                decodeScanFrame(yuv, frameDataWidth, frameWidth, frameHeight);
                            } catch (Exception e) {
                                Log.e("Fyne", "live QR decode failed", e);
                            } finally {
                                scanDecoding.set(false);
                            }
                        }
                    });
                } catch (Exception e) {
                    scanDecoding.set(false);
                    Log.e("Fyne", "live QR scan submit failed", e);
                }
            } catch (Exception e) {
                scanDecoding.set(false);
                Log.e("Fyne", "analysis frame failed", e);
            } finally {
                image.close();
            }
        }
    };

    private void decodeScanFrame(byte[] yuv, int dataWidth, int width, int height) throws Exception {
        PlanarYUVLuminanceSource source = new PlanarYUVLuminanceSource(yuv, dataWidth, height,
                0, 0, width, height, false);
        BinaryBitmap bitmap = new BinaryBitmap(new HybridBinarizer(source));
        Result[] results;
        try {
            results = new QRCodeMultiReader().decodeMultiple(bitmap, SCAN_HINTS);
        } catch (Exception notFound) {
            return; // com.google.zxing.ReaderException for "no QR in this frame"
        }
        if (results == null) {
            return;
        }
        for (Result result : results) {
            String text = result == null ? null : result.getText();
            if (text == null) {
                continue;
            }
            text = text.trim();
            if (text.isEmpty() || !scanPayloads.add(text)) {
                continue;
            }
            callback.onScan(text);
        }
    }

    private void handleImage(Image image) {
        final byte[] bytes;
        try {
            ByteBuffer buffer = image.getPlanes()[0].getBuffer();
            bytes = new byte[buffer.remaining()];
            buffer.get(bytes);
        } finally {
            image.close();
        }
        final String uri = saveImage(bytes);
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                callback.onPhoto(uri);
            }
        });
    }

    private String saveImage(byte[] jpeg) {
        try {
            String name = "IMG_" + System.currentTimeMillis() + ".jpg";
            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
            values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            Uri uri;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES);
                uri = activity.getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            } else {
                File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES);
                if (!dir.exists()) {
                    dir.mkdirs();
                }
                File file = new File(dir, name);
                uri = Uri.fromFile(file);
            }
            if (uri == null) {
                return "";
            }
            OutputStream out = activity.getContentResolver().openOutputStream(uri);
            if (out == null) {
                return "";
            }
            out.write(jpeg);
            out.close();
            return uri.toString();
        } catch (Exception e) {
            Log.e("Fyne", "saveImage failed", e);
            return "";
        }
    }

    private String selectCamera(CameraManager manager) throws Exception {
        String first = null;
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics c = manager.getCameraCharacteristics(id);
            Integer facing = c.get(CameraCharacteristics.LENS_FACING);
            Log.i("Fyne", "selectCamera: id=" + id + " facing=" + facing);
            if (first == null) {
                first = id;
            }
            if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                return id;
            }
        }
        Log.i("Fyne", "selectCamera: no back camera, using id=" + first);
        return first;
    }

    private Size chooseSize(Size[] sizes) {
        if (sizes == null || sizes.length == 0) {
            return new Size(1280, 720);
        }
        Size best = sizes[0];
        for (Size s : sizes) {
            if (Math.abs(s.getHeight() - 720) < Math.abs(best.getHeight() - 720)) {
                best = s;
            } else if (s.getHeight() == best.getHeight() && s.getWidth() > best.getWidth()) {
                best = s;
            }
        }
        return best;
    }

    private static double aspect(Size size) {
        if (size.getHeight() == 0) {
            return 1;
        }
        return (double) size.getWidth() / (double) size.getHeight();
    }

    /**
     * Picks a still capture size around 1080p with the same aspect ratio as the
     * preview. Falls back to the preview size when no suitable larger size exists.
     */
    private Size chooseCaptureSize(Size[] sizes, Size preview) {
        if (sizes == null || sizes.length == 0) {
            return preview;
        }
        double targetAspect = aspect(preview);
        Size best = null;
        double bestScore = Double.MAX_VALUE;
        for (Size s : sizes) {
            double aspectDiff = Math.abs(aspect(s) - targetAspect);
            if (aspectDiff > 0.2) {
                continue;
            }
            int longest = Math.max(s.getWidth(), s.getHeight());
            if (longest > 1920) {
                continue;
            }
            double score = Math.abs(s.getHeight() - 1080) + aspectDiff * 500;
            if (score < bestScore) {
                bestScore = score;
                best = s;
            }
        }
        return best != null ? best : preview;
    }

    /** Picks a YUV analysis size around 720p with the same aspect ratio as the preview. */
    private Size chooseAnalysisSize(Size[] sizes, Size preview) {
        if (sizes == null || sizes.length == 0) {
            return null;
        }
        double targetAspect = aspect(preview);
        Size best = null;
        double bestScore = Double.MAX_VALUE;
        for (Size s : sizes) {
            double aspectDiff = Math.abs(aspect(s) - targetAspect);
            double score = Math.abs(s.getHeight() - 720) + aspectDiff * 500;
            if (score < bestScore) {
                bestScore = score;
                best = s;
            }
        }
        if (best == null || Math.abs(aspect(best) - targetAspect) > 0.2) {
            return null;
        }
        return best;
    }
}
