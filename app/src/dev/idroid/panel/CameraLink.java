// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.camera2.*;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.hardware.display.DisplayManager;
import android.content.Context;
import android.view.Display;
import android.util.DisplayMetrics;
import android.util.Range;
import android.util.Size;
import android.util.SizeF;
import android.media.Image;
import android.media.ImageReader;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;
import java.io.Closeable;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.json.JSONException;
import dev.idroid.panel.CameraSelection.Request;

/** Foreground Android endpoint for the guest capture service's camera streams. */
final class CameraLink implements Closeable {
    static final String ENABLED = "iphone_camera_enabled";
    static final String HAS_WIDE = "camera_has_ultra_wide";
    static final String PREFER_WIDE = "iphone_prefer_ultra_wide";
    static final String REAR_MODULE = "iphone_rear_camera_module";
    static final String HAS_REAR_MODULES = "camera_has_rear_modules";
    static final int REQUEST = 71;
    private static final String TAG = "iDroidCamera";
    private static volatile String lastLoggedInventory;
    private final Activity activity;
    private final HandlerThread thread = new HandlerThread("camera-frames");
    private final Handler handler;
    private final HandlerThread socketThread = new HandlerThread("camera-socket");
    private final Handler sender;
    private static final class Client {
        final LocalSocket socket;
        final boolean front;
        /** The back camera at its widest zoom ratio, the guest's "Back Ultra Wide Camera". */
        final boolean wide;
        /** The back camera at its telephoto zoom ratio, the guest's "Back Telephoto Camera". */
        final boolean tele;
        // Camera handler only. Each shutter byte needs its own frame on a preview-only stream.
        int pendingPreviewShots;
        boolean asked; // UI thread only, once per guest connection
        // The guest reads the frame sizes once, at the start of its connection: what it was
        // told, as the streams deliver them (before rotation), for every camera opened after.
        String sentCameraId;
        Size sentPreview, sentStill;
        boolean sentSwap;
        /** Frame rate the guest's capture stream asked for; Android's default range is 30. */
        volatile int fps = 30;
        /** The shape of the guest's first video output, when it announced one. */
        Size wanted;
        /** The camera confirmed that it applies no edge enhancement to the stream's frames: they
         *  carry bit 7 of the kind byte and the guest sharpens them itself. Camera handler writes
         *  it after the stream's first capture result; the image listener reads it. */
        volatile boolean unsharpened;
        Client(LocalSocket socket, boolean front, boolean wide, boolean tele) {
            this.socket = socket;
            this.front = front;
            this.wide = wide;
            this.tele = tele;
        }
    }

    private final File path;
    private LocalSocket bound;
    private LocalServerSocket listener;
    private volatile Client current;
    private final List<LocalSocket> encoders = new ArrayList<>();
    private volatile boolean closed;
    private volatile boolean paused;
    private boolean requestingPermission; // UI thread only
    /** Android's camera went from under an open stream: open it again on the next resume. */
    private volatile boolean lost;
    private Client activeClient;
    /** Camera handler only. Counts the opens and releases: a callback of an earlier one is stale. */
    private int generation;
    /** Timed retries, and hardware errors, since the last frame or resume. */
    private volatile int retries, errors;
    private static final int LIMIT = 5;
    private final Runnable retry = this::recover;
    private final TorchLink.CameraTorch torch = this::setTorch;
    private boolean torchOn; // Camera handler only
    private final CameraManager.AvailabilityCallback availability = new CameraManager.AvailabilityCallback() {
        // Any camera: with no concurrent cameras, letting another one go frees ours too.
        @Override public void onCameraAvailable(String id) { recover(); }
        @Override public void onCameraAccessPrioritiesChanged() { recover(); }
    };
    private CameraDevice camera;
    private ImageReader reader;
    private ImageReader stillReader;
    private CameraCaptureSession session;
    private Integer cameraRotation;
    /** CONTROL_ZOOM_RATIO for every request of the open camera, or null for none. */
    private Float zoomRatio;
    /** The name the guest's ultrawide lens has in the capabilities and the D27 profile. */
    static final String ULTRA_WIDE = "Back Ultra Wide Camera";
    /** The name the guest's telephoto lens has in the capabilities and the D27 profile. */
    static final String TELEPHOTO = "Back Telephoto Camera";
    private int copyRotation;
    private static final long WARM_HOLD_MS = 1500L;
    private final Runnable idleRelease = this::releaseCamera;
    private String openCameraId;
    private Size openPreviewSize, openStillSize;
    private int openFps;
    private int openCopyRotation;
    private Integer openCameraRotation;
    private boolean openHasZoomRange;
    private boolean openSupportsOis;
    private float openMinZoom = 1.0f, openMaxZoom = 1.0f;
    private List<CameraLensOverlay.Stop> openLensStops;
    private boolean openUnsharpened;
    private OutputStream activeOut;
    private final CameraLensOverlay lensOverlay;
    private boolean inventoryLogged; // Camera handler only
    private String lastLoggedSelection; // Camera handler only

    CameraLink(Activity activity) throws IOException {
        this.activity = activity;
        this.lensOverlay = new CameraLensOverlay(activity, this::setLiveZoom);
        path = new File(Kernel.home(activity), "camera.sock");  // beside the root: where ikernel looks
        path.delete();
        bound = new LocalSocket(LocalSocket.SOCKET_STREAM);
        bound.bind(new LocalSocketAddress(path.toString(), LocalSocketAddress.Namespace.FILESYSTEM));
        listener = new LocalServerSocket(bound.getFileDescriptor());
        thread.start();
        handler = new Handler(thread.getLooper());
        CameraManager manager = activity.getSystemService(CameraManager.class);
        if (manager != null) manager.registerAvailabilityCallback(availability, handler);
        socketThread.start();
        sender = new Handler(socketThread.getLooper());
        new Thread(this::serve, "camera-link").start();
    }

    private void serve() {
        while (!closed) {
            try {
                LocalSocket peer = listener.accept();
                if (closed) {
                    try { peer.close(); } catch (IOException ignored) {}
                    break;
                }
                new Thread(() -> handleClient(peer), "camera-peer").start();
            } catch (IOException e) {
                if (!closed) Log.w("iDroidCamera", "Capture listener closed", e);
            }
        }
    }

    private void handleClient(LocalSocket peer) {
        Client client = null;
        try (LocalSocket socket = peer) {
            if (socket.getPeerCredentials().getUid() != android.os.Process.myUid()) return;
            // A UHD frame is 12.4 MB; with the default 224 KB buffer the sender blocks and wakes
            // the guest some sixty times per frame, which stretches the copy past a frame interval.
            socket.setSendBufferSize(4 * 1024 * 1024);
            socket.setReceiveBufferSize(4 * 1024 * 1024);
            socket.setSoTimeout(5000);
            InputStream in = new LocalSocketInput(socket.getInputStream());
            int mode = in.read();
            if (mode == 8) {
                synchronized (this) {
                    if (closed) return;
                    encoders.add(socket);
                }
                try { VideoEncoderLink.serve(socket); }
                finally {
                    synchronized (this) { encoders.remove(socket); }
                }
                return;
            }
            // 9: the back camera at its telephoto zoom ratio, the telephoto stream.
            if (mode != 5 && mode != 6 && mode != 7 && mode != 9) return;
            // The guest announces the stream's frame rate and output shape right after opening
            // the device. An older provider sends nothing here: wait briefly and keep Android's
            // defaults.
            int initialFps = 0;
            boolean still = false;
            Size wanted = null;
            Control control = new Control();
            socket.setSoTimeout(0);
            for (long wait = 1000; waitBytes(in, wait); wait = 30) {
                readControl(in, control);
                if (control.kind == Control.RATE) {
                    initialFps = control.fps;
                    if (wanted != null) break;
                } else if (control.kind == Control.SHAPE) {
                    wanted = new Size(control.width, control.height);
                    if (initialFps > 0) break;
                } else if (control.kind == Control.STILL) {
                    still = true;
                    break;
                }
            }
            client = new Client(socket, mode == 7, mode == 6, mode == 9);
            if (initialFps > 0) client.fps = initialFps;
            client.wanted = wanted;
            Client previous;
            synchronized (this) {
                if (closed) return;
                previous = current;
                current = client;
            }
            if (previous != null) {
                // Keep the camera session warm across rapid lens switches (0.6x / 1x / tele).
                handler.post(() -> detachClient(previous));
                disconnect(previous.socket);
            }
            Client active = client;
            activity.runOnUiThread(() -> startWhenAllowed(active));
            if (still) handler.post(() -> captureStill(active));
            for (;;) {
                try {
                    readControl(in, control);
                } catch (EOFException e) {
                    break;
                }
                // The shape is announced once, with the frame rate; later ones are not acted on.
                if (control.kind == Control.STILL) handler.post(() -> captureStill(active));
                else if (control.kind == Control.RATE) {
                    final int fps = control.fps;
                    handler.post(() -> applyFps(active, fps));
                } else if (control.kind == Control.COUNTS) {
                    Log.i("iDroidCamera", "provider: " + control.read + " frames in, " + control.emitted
                            + " given to the capture graph, no buffer for " + control.noBuffer);
                }
            }
        } catch (IOException e) {
            if (!closed) Log.w("iDroidCamera", "Capture connection closed", e);
        } finally {
            if (client != null) {
                Client finishing = client;
                boolean wasCurrent;
                synchronized (this) {
                    wasCurrent = (current == finishing);
                    if (wasCurrent) current = null;
                }
                if (wasCurrent) Log.i("iDroidCamera", "stream ended" + (paused ? " while away" : ""));
                if (wasCurrent) handler.post(() -> detachClient(finishing));
            }
        }
    }

    // True when the stream has something to read within wait milliseconds. A LocalSocket's
    // read timeout ends in EAGAIN, an IOException, not in a SocketTimeoutException: look
    // before reading instead of reading with a timeout.
    private static boolean waitBytes(java.io.InputStream in, long wait) throws IOException {
        long until = SystemClock.elapsedRealtime() + wait;
        for (;;) {
            if (in.available() > 0) return true;
            long left = until - SystemClock.elapsedRealtime();
            if (left <= 0) return false;
            try { Thread.sleep(Math.min(left, 10L)); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    /** One guest control message: 1 asks for a still, 2 names a frame rate, 3 counts frames,
     *  4 names the shape of its first output. */
    private static final class Control {
        static final int STILL = 1, RATE = 2, COUNTS = 3, SHAPE = 4;
        int kind, fps, read, emitted, noBuffer, width, height;
    }

    // Fills one message from the guest: a command byte, then little-endian 32-bit words: for 2
    // a frame rate; for 3 three counts (frames read, given to the capture graph, and with no
    // buffer for them); for 4 a width and a height.
    private static void readControl(InputStream in, Control control) throws IOException {
        int command = in.read();
        if (command < 0) throw new EOFException();
        control.kind = command;
        if (command == Control.STILL) return;
        int words = command == Control.RATE ? 1 : command == Control.SHAPE ? 2 : command == Control.COUNTS ? 3 : 0;
        if (words == 0) throw new IOException("Bad camera control " + command);
        byte[] bytes = new byte[words * 4];
        int got = 0;
        while (got < bytes.length) {
            int n = in.read(bytes, got, bytes.length - got);
            if (n < 0) throw new EOFException();
            got += n;
        }
        int[] value = new int[words];
        for (int i = 0; i < words; i++)
            value[i] = (bytes[4 * i] & 255) | (bytes[4 * i + 1] & 255) << 8 | (bytes[4 * i + 2] & 255) << 16
                    | (bytes[4 * i + 3] & 255) << 24;
        if (command == Control.RATE) {
            if (value[0] < 1 || value[0] > 240) throw new IOException("Bad camera frame rate " + value[0]);
            control.fps = value[0];
        } else if (command == Control.SHAPE) {
            if (value[0] < 2 || value[1] < 2 || value[0] > 8192 || value[1] > 8192)
                throw new IOException("Bad camera frame shape " + value[0] + "x" + value[1]);
            control.width = value[0];
            control.height = value[1];
        } else {
            control.read = value[0];
            control.emitted = value[1];
            control.noBuffer = value[2];
        }
    }

    /** Camera handler thread. Android fixes the frame-rate range when a session is configured. */
    private void applyFps(Client client, int fps) {
        if (current != client || activeClient != client) return;
        if (client.fps == fps) return;
        client.fps = fps;
        Log.i("iDroidCamera", "frame rate " + fps);
        if (session == null || paused || closed) return;
        try {
            session.close();
            session = null;
            configureSession(client);
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            Log.w("iDroidCamera", "Cannot change frame rate", e);
            lose();
        }
    }

    private void startWhenAllowed(Client client) {
        if (closed || paused || current != client || requestingPermission) return;
        if (granted()) handler.post(() -> open(client));
        else if (!client.asked) {
            client.asked = requestingPermission = true;
            activity.requestPermissions(new String[]{Manifest.permission.CAMERA}, REQUEST);
        }
    }

    private boolean granted() {
        return activity.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    void permissionResult(boolean allowed) {
        requestingPermission = false;
        Client client = current;
        if (closed || client == null) return;
        client.asked = true;
        if (allowed) handler.post(() -> open(client));
        // A denial must not cut the guest socket. The user can grant access in Android
        // settings and return to the same preview without relaunching Camera.
        else if (!paused) android.widget.Toast.makeText(activity, R.string.camera_permission_off,
                android.widget.Toast.LENGTH_LONG).show();
    }

    private void open(Client client) {
        open(client, false);
    }

    private void open(Client client, boolean forcePrimary) {
        if (closed || paused || current != client || !granted()) return;
        handler.removeCallbacks(idleRelease);
        handler.removeCallbacks(retry);
        final int opened = generation;
        Log.i(TAG, "open client front=" + client.front + " wide=" + client.wide + " tele=" + client.tele);
        CameraManager manager = activity.getSystemService(CameraManager.class);
        if (manager == null) { disconnect(client.socket); return; }
        boolean selectedPrimary = true;
        String selectedId = null;
        try {
            Source picked = null;
            List<CameraModules.BackCameraInfo> inspectedBack = null;
            if (client.front) {
                picked = sources(activity, manager, Request.FRONT, client.sentCameraId).selected();
            } else {
                InspectResult inspect = inspectBackCameras(activity, manager);
                inspectedBack = inspect.backCameras;
                if (!inventoryLogged) {
                    logInventoryIfChanged(inspect.allIds, inspect.backCameras, true);
                    inventoryLogged = true;
                } else {
                    logInventoryIfChanged(inspect.allIds, inspect.backCameras, false);
                }
                String rearPref = (!forcePrimary && Device.current(activity) == Device.PHONE)
                        ? readRearPreference(activity)
                        : CameraModules.KEY_AUTO;
                if (client.tele) {
                    // Prefer a directly openable physical telephoto id (e.g. Xiaomi), then fall
                    // back to the logical camera at its optical telephoto CONTROL_ZOOM_RATIO
                    // (e.g. Samsung where physical telephoto ids are not exposed for direct open).
                    List<String> teleCandidates = teleAdvertised != null ? teleAdvertised : telephotoCandidates(manager);
                    Log.i(TAG, "tele open candidates=" + teleCandidates);
                    if (!teleCandidates.isEmpty()) {
                        String telephotoId = teleCandidates.get(0);
                        CameraCharacteristics info = manager.getCameraCharacteristics(telephotoId);
                        Size[] sizes = yuvSizes(info);
                        Size still = sizes == null ? null : stillSize(activity, info, sizes);
                        if (still != null) {
                            picked = new Source(telephotoId, info, sizes, still, telephotoCropZoom(manager, info));
                            selectedPrimary = false;
                            logSelection("tele(9)", "physical", picked.id, picked.zoom, "tele-physical", false);
                        }
                    }
                    if (picked == null) {
                        CameraModules.RearModule logicalTele = CameraModules.logicalTelephotoModule(inspect.backCameras, rearPref);
                        if (logicalTele != null) {
                            CameraCharacteristics info = inspect.characteristicsById.get(logicalTele.cameraId);
                            Size[] sizes = inspect.sizesById.get(logicalTele.cameraId);
                            Size still = info != null && sizes != null ? stillSize(activity, info, sizes) : null;
                            if (still != null) {
                                picked = new Source(logicalTele.cameraId, info, sizes, still, logicalTele.zoomRatio);
                                selectedPrimary = false;
                                logSelection("tele(9)", "logical:" + rearPref, picked.id, picked.zoom, "tele-logical-zoom", false);
                            }
                        }
                    }
                } else {
                    String effectivePref = rearPref;
                    if (!client.wide) {
                        CameraModules.RearModule teleMod = CameraModules.logicalTelephotoModule(inspect.backCameras, rearPref);
                        if (teleMod != null && teleMod.key.equals(rearPref)) {
                            effectivePref = CameraModules.KEY_AUTO;
                        }
                    }
                    CameraModules.Selection selected = CameraModules.selectRear(
                            inspect.backCameras, !forcePrimary && client.wide, effectivePref);
                    if (selected != null) {
                        if (client.sentPreview != null) {
                            CameraCharacteristics selInfo = inspect.characteristicsById.get(selected.cameraId);
                            int selRot = selInfo != null ? softwareRotationFor(selInfo) : 0;
                            boolean selSwap = selRot == 90 || selRot == 270;
                            if (!supportsSizes(inspect.sizesById.get(selected.cameraId), client.sentPreview, client.sentStill)
                                    || selSwap != client.sentSwap) {
                                if (!selected.isPrimaryDefault) {
                                    Log.w(TAG, "Camera2 id=" + selected.cameraId
                                            + " incompatible with active guest stream; falling back to primary");
                                    CameraModules.Selection fallback = CameraModules.selectRear(
                                            inspect.backCameras, false, CameraModules.KEY_AUTO);
                                    if (fallback != null) selected = fallback;
                                }
                            }
                        }
                        selectedPrimary = selected.isPrimaryDefault;
                        logSelection(client.wide ? "back-wide(6)" : "back(5)", effectivePref,
                                selected.cameraId, selected.zoomRatio, selected.reason, selected.fallback);
                        CameraCharacteristics info = inspect.characteristicsById.get(selected.cameraId);
                        Size[] sizes = inspect.sizesById.get(selected.cameraId);
                        Size still = info != null && sizes != null ? stillSize(activity, info, sizes) : null;
                        if (still != null) {
                            picked = new Source(selected.cameraId, info, sizes, still, selected.zoomRatio);
                        }
                    }
                }
            }
            final Source source = picked;
            if (source != null) {
                selectedId = source.id;
                final boolean isPrimaryDefault = selectedPrimary;
                final List<CameraLensOverlay.Stop> stops = client.front
                        ? Collections.emptyList()
                        : buildLensStops(inspectedBack, source.id);
                CameraCharacteristics info = source.info;
                final boolean infoOis = supportsOis(manager, info);
                final Range<Float> zoomRange = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                        ? info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                        : null;
                final boolean infoHasZoomRange = hasZoomRange(info);
                final float infoMinZoom = infoHasZoomRange && zoomRange != null ? zoomRange.getLower() : 1.0f;
                final float infoMaxZoom = infoHasZoomRange && zoomRange != null ? zoomRange.getUpper() : 1.0f;
                Integer mount = info.get(CameraCharacteristics.SENSOR_ORIENTATION);
                int degrees = mount == null ? 0 : (mount + 270) % 360;
                Integer rotation = scalerRotation(info, degrees);
                int softwareRotation = rotation != null && rotation != CaptureRequest.SCALER_ROTATE_AND_CROP_NONE
                        ? 0 : degrees;
                Size still = client.sentStill != null ? client.sentStill : source.still;
                Size preview = client.sentPreview != null ? client.sentPreview
                        : frameSize(client.wanted, softwareRotation, source.sizes, previewSize(activity, source.sizes));
                if (preview == null) preview = still;
                final int fps = client.fps;
                boolean wantStillReader = !still.equals(preview);
                boolean canReuse = camera != null && session != null && reader != null
                        && !lost
                        && source.id.equals(openCameraId)
                        && preview.equals(openPreviewSize)
                        && (wantStillReader ? (stillReader != null && still.equals(openStillSize)) : (stillReader == null))
                        && fps == openFps
                        && softwareRotation == openCopyRotation
                        && Objects.equals(rotation, openCameraRotation);
                if (canReuse) {
                    try {
                        OutputStream out = client.socket.getOutputStream();
                        if (client.sentPreview == null) {
                            ImageReader activeStill = stillReader != null ? stillReader : reader;
                            boolean swap = softwareRotation == 90 || softwareRotation == 270;
                            ByteBuffer dimensions = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
                            for (ImageReader src : new ImageReader[]{reader, activeStill})
                                dimensions.putInt(swap ? src.getHeight() : src.getWidth()).putInt(swap ? src.getWidth() : src.getHeight());
                            out.write(dimensions.array());
                            client.sentCameraId = camera.getId();
                            client.sentPreview = new Size(reader.getWidth(), reader.getHeight());
                            client.sentStill = new Size(activeStill.getWidth(), activeStill.getHeight());
                            client.sentSwap = swap;
                        }
                        lost = false;
                        zoomRatio = source.zoom;
                        openLensStops = stops;
                        openSupportsOis = infoOis;
                        openMinZoom = infoMinZoom;
                        openMaxZoom = infoMaxZoom;
                        client.unsharpened = (fps > 30) && openUnsharpened;
                        activeClient = client;
                        activeOut = out;
                        session.setRepeatingRequest(
                                request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface(), fps),
                                captureResultCallback(client, fps), handler);
                        TorchLink.cameraStreaming(camera.getId(), torch);
                        if (!stops.isEmpty() && !client.front) {
                            lensOverlay.show(stops, zoomRatio != null ? zoomRatio : 1.0f);
                        } else {
                            lensOverlay.hide();
                        }
                        Log.i(TAG, "Camera2 reuse " + camera.getId() + " preview " + preview.getWidth() + "x"
                                + preview.getHeight() + " still " + still.getWidth() + "x" + still.getHeight()
                                + " zoom " + (zoomRatio == null ? "default" : CameraModules.formatFloat(zoomRatio))
                                + (fps > 30 ? " fps " + fps : ""));
                        return;
                    } catch (CameraAccessException | IllegalStateException e) {
                        Log.w(TAG, "Camera2 reuse failed; reopening camera " + source.id, e);
                    } catch (IOException e) {
                        disconnect(client.socket);
                        return;
                    }
                }
                releaseCamera();
                lost = false;
                activeClient = client;
                final int reopen = generation;
                try {
                    manager.openCamera(source.id, new CameraDevice.StateCallback() {
                        @Override public void onOpened(CameraDevice device) {
                            if (reopen != generation || current != client || closed || paused) {
                                device.close();
                                return;
                            }
                            Log.i(TAG, "opened camera " + device.getId() + " current=" + (current == client));
                            camera = device;
                            openCameraId = device.getId();
                            openCameraRotation = rotation;
                            openCopyRotation = softwareRotation;
                            openHasZoomRange = infoHasZoomRange;
                            openSupportsOis = infoOis;
                            openMinZoom = infoMinZoom;
                            openMaxZoom = infoMaxZoom;
                            openLensStops = stops;
                            openUnsharpened = false;
                            cameraRotation = rotation;
                            zoomRatio = source.zoom;
                            copyRotation = softwareRotation;
                            startPreview(client, source);
                        }
                        @Override public void onDisconnected(CameraDevice device) {
                            if (reopen != generation) { device.close(); return; }
                            Log.w(TAG, "camera disconnected " + device.getId());
                            if (camera == device) releaseCamera();
                            else device.close();
                            Log.w(TAG, "Android took the camera away");
                            lose();  // the guest stays: iOS does not reconnect a cut stream
                        }
                        @Override public void onError(CameraDevice device, int error) {
                            if (reopen != generation) { device.close(); return; }
                            Log.w(TAG, "camera error " + device.getId() + " error=" + error);
                            if (camera == device) releaseCamera();
                            else device.close();
                            if (!client.front && !client.wide && !client.tele
                                    && !forcePrimary && !isPrimaryDefault && client.sentPreview == null) {
                                Log.w(TAG, "Falling back to primary rear camera after open error on id " + device.getId());
                                open(client, true);
                                return;
                            }
                            if (error == ERROR_CAMERA_DEVICE || error == ERROR_CAMERA_SERVICE) errors++;
                            lose();
                        }
                    }, handler);
                    return;
                } catch (IllegalArgumentException e) {
                    // A physical-only id that Camera2 does not let third-party apps open
                    // directly: fall back to primary when allowed, else report lens gone.
                    Log.w(TAG, "camera " + source.id + " cannot be opened directly", e);
                    if (!client.front && !client.wide && !client.tele
                            && !forcePrimary && !isPrimaryDefault && client.sentPreview == null) {
                        Log.w(TAG, "Falling back to primary rear camera after IllegalArgumentException on id " + source.id);
                        open(client, true);
                        return;
                    }
                }
            } else {
                releaseCamera();
            }
        } catch (CameraAccessException | SecurityException e) {
            releaseCamera();
            Log.w(TAG, "Cannot open requested camera", e);
            if (!client.front && !client.wide && !client.tele
                    && !forcePrimary && !selectedPrimary && client.sentPreview == null && selectedId != null) {
                Log.w(TAG, "Falling back to primary rear camera after exception on id " + selectedId);
                open(client, true);
                return;
            }
            if (e instanceof CameraAccessException) {  // in use elsewhere, for now
                lose();
                return;
            }
        }
        disconnect(client.socket);
    }

    private void logSelection(
            String stream, String pref, String cameraId, Float zoom, String reason, boolean fallback) {
        String selKey = stream + ":" + pref + "->" + cameraId + "@" + zoom + ":" + reason;
        if (selKey.equals(lastLoggedSelection)) return;
        lastLoggedSelection = selKey;
        Log.i(TAG, "Camera2 select: stream=" + stream
                + " pref=" + pref + " -> id=" + cameraId
                + " zoomRatio=" + (zoom == null ? "default" : CameraModules.formatFloat(zoom))
                + " reason=" + reason + (fallback ? " (fallback)" : ""));
    }

    private static int softwareRotationFor(CameraCharacteristics info) {
        Integer mount = info.get(CameraCharacteristics.SENSOR_ORIENTATION);
        int degrees = mount == null ? 0 : (mount + 270) % 360;
        Integer rotation = scalerRotation(info, degrees);
        return rotation != null && rotation != CaptureRequest.SCALER_ROTATE_AND_CROP_NONE ? 0 : degrees;
    }

    private static boolean supportsSizes(Size[] sizes, Size sentPreview, Size sentStill) {
        if (sizes == null) return false;
        boolean hasPreview = sentPreview == null;
        boolean hasStill = sentStill == null;
        for (Size s : sizes) {
            if (!hasPreview && s.equals(sentPreview)) hasPreview = true;
            if (!hasStill && s.equals(sentStill)) hasStill = true;
            if (hasPreview && hasStill) return true;
        }
        return false;
    }

    private static Size[] yuvSizes(CameraCharacteristics info) {
        StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        return map == null ? null : map.getOutputSizes(ImageFormat.YUV_420_888);
    }

    private static Size previewSize(Context context, Size[] sizes) {
        int w = 0, h = 0;
        DisplayManager dm = context.getSystemService(DisplayManager.class);
        Display display = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
        if (display != null) {
            Display.Mode mode = display.getMode();
            w = mode.getPhysicalWidth();
            h = mode.getPhysicalHeight();
        }
        if (w <= 0 || h <= 0) {
            DisplayMetrics metrics = context.getResources().getDisplayMetrics();
            w = metrics.widthPixels;
            h = metrics.heightPixels;
        }
        if (w <= 0 || h <= 0) {
            w = 1920;
            h = 1080;
        }
        // Camera2 PREVIEW is bounded by the display and 1080p when paired with maximum YUV.
        return selectSize(sizes, Math.min(1920, Math.max(w, h)),
                          Math.min(1080, Math.min(w, h)));
    }

    // The shape the guest asked for, when the camera has it among its YUV sizes and it is no
    // larger than 1080p: frames in that shape spare the guest's scaler the cut and scale of
    // every frame. The sensor lies on its side, so the stream has the turned shape when the
    // frames are turned in software here. UHD (up to 3840x2160) is allowed for the 4K30
    // recording mode when Camera2 lists that exact YUV size.
    private static Size frameSize(Size wanted, int rotation, Size[] sizes, Size fallback) {
        if (wanted == null || fallback == null || (wanted.getWidth() & 1) != 0 || (wanted.getHeight() & 1) != 0
                || (long) wanted.getWidth() * wanted.getHeight() > 3840L * 2160L) return fallback;
        Size stream = rotation == 90 || rotation == 270 ? new Size(wanted.getHeight(), wanted.getWidth()) : wanted;
        for (Size size : sizes)
            if (size.equals(stream)) return stream;
        return fallback;
    }

    // The size of the continuous (repeating) stream, as opposed to the still burst's: the
    // profile's video formats are advertised from it, never from the still size. It is UHD where
    // Camera2 streams that YUV output at 30 fps or faster (so 4K is offered only where the
    // repeating stream really carries those pixels, not a 1080p upscale), else the preview
    // size, which Camera2 bounds by the display and 1080p.
    private static Size videoSize(Context context, CameraCharacteristics info, Size[] sizes) {
        Size uhd = constrainedMemory(context) ? null : uhdStreamSize(info, sizes);
        return uhd != null ? uhd : previewSize(context, sizes);
    }

    private static Size uhdStreamSize(CameraCharacteristics info, Size[] sizes) {
        StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map == null || sizes == null) return null;
        Size uhd = new Size(3840, 2160);
        for (Size size : sizes) {
            if (!size.equals(uhd)) continue;
            long min = map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, size);
            if (min > 0 && min <= 34000000L) return size;
        }
        return null;
    }

    private static boolean constrainedMemory(Context context) {
        ActivityManager am = context.getSystemService(ActivityManager.class);
        if (am == null) return false;
        ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(info);
        // 8 GB phones expose ~7.3–7.8 GiB totalMem; 12 GB+ phones expose >10.5 GiB.
        return info.totalMem > 0 && info.totalMem <= 9L * 1024 * 1024 * 1024;
    }

    private static Size stillSize(Context context, CameraCharacteristics info, Size[] sizes) {
        // On 8 GB devices, pairing a 12 MP YUV_420_888 burst stream with preview causes
        // Android's camera HAL (DMA-BUF/ISP rings), ImageReader, and guest pixel-buffer
        // pools to spike hundreds of megabytes and trigger Android LMK seconds after
        // opening Camera. Reuse the preview stream for stills on 8 GB phones, falling
        // back to the smallest valid YUV size if no preview size fits the display.
        if (constrainedMemory(context)) {
            Size preview = previewSize(context, sizes);
            if (preview != null) return preview;
            return selectSmallestSize(sizes, 4096, 3072);
        }
        int[] caps = info.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (caps != null) {
            for (int cap : caps)
                if (cap == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE)
                    return selectSize(sizes, 4096, 3072);
        }
        return previewSize(context, sizes);
    }

    static Size selectSmallestSize(Size[] sizes, int maxLongSide, int maxShortSide) {
        Size best = null;
        long bestArea = Long.MAX_VALUE;
        for (Size size : sizes) {
            int w = size.getWidth(), h = size.getHeight();
            long longSide = Math.max(w, h), shortSide = Math.min(w, h);
            if (((w | h) & 1) != 0 || longSide > maxLongSide || shortSide > maxShortSide) continue;
            long area = (long) w * h;
            if (area < bestArea) {
                best = size;
                bestArea = area;
            }
        }
        return best;
    }

    // Prefer pixels that survive the guest sensor's 4:3 crop within the stream's budget.
    static Size selectSize(Size[] sizes, int maxLongSide, int maxShortSide) {
        Size best = null;
        long bestUsable = 0, bestArea = Long.MAX_VALUE;
        for (Size size : sizes) {
            int w = size.getWidth(), h = size.getHeight();
            long area = (long) w * h;
            long longSide = Math.max(w, h), shortSide = Math.min(w, h);
            if (((w | h) & 1) != 0 || longSide > maxLongSide || shortSide > maxShortSide) continue;
            long usable = Math.min(longSide, shortSide * 4 / 3) * Math.min(shortSide, longSide * 3 / 4);
            if (usable > bestUsable || (usable == bestUsable && area < bestArea)) {
                best = size;
                bestUsable = usable;
                bestArea = area;
            }
        }
        return best;
    }

    /**
     * The lowest CONTROL_ZOOM_RATIO of a camera whose range goes below 1x (a logical camera that
     * switches to its ultrawide lens there, as the S24 Ultra's back camera does at 0.6x), or null.
     */
    /** Diagonal of a sensor, millimetres. */
    private static double sensorDiagonal(SizeF sensor) {
        return Math.hypot(sensor.getWidth(), sensor.getHeight());
    }

    /** The first back camera with a focal length and sensor size: the wide reference (1x). */
    private static CameraCharacteristics wideReference(CameraManager manager) throws CameraAccessException {
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics c = manager.getCameraCharacteristics(id);
            Integer facing = c.get(CameraCharacteristics.LENS_FACING);
            if (facing == null || facing != CameraCharacteristics.LENS_FACING_BACK) continue;
            float[] f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            SizeF s = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
            if (f != null && f.length > 0 && f[0] > 0 && s != null && s.getWidth() > 0 && s.getHeight() > 0)
                return c;
        }
        return null;
    }

    /**
     * How many times narrower the telephoto lens's field of view is than the wide camera's, as
     * optics give it: focal length over sensor diagonal for each, or 0 where not readable.
     */
    private static double telephotoOpticalZoom(CameraManager manager, CameraCharacteristics tele)
            throws CameraAccessException {
        float[] tf = tele.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        SizeF ts = tele.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (tf == null || tf.length == 0 || tf[0] <= 0 || ts == null || ts.getWidth() <= 0 || ts.getHeight() <= 0)
            return 0;
        CameraCharacteristics wide = wideReference(manager);
        if (wide == null) return 0;
        float[] wf = wide.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        SizeF ws = wide.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (wf == null || wf.length == 0 || wf[0] <= 0 || ws == null || ws.getWidth() <= 0 || ws.getHeight() <= 0)
            return 0;
        return (tf[0] / sensorDiagonal(ts)) / (wf[0] / sensorDiagonal(ws));
    }

    /** The vendor's 35mm-equivalent focal length (a private tag, e.g. com.xiaomi.sensor.info.focalLength35mm). */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Float focalLength35mm(CameraCharacteristics info) {
        for (CameraCharacteristics.Key<?> key : info.getKeys()) {
            String name;
            try {
                name = key.getName();
            } catch (RuntimeException e) {
                continue;
            }
            if (name == null || !name.endsWith("sensor.info.focalLength35mm")) continue;
            try {
                Object v = info.get((CameraCharacteristics.Key) key);
                if (v instanceof float[] && ((float[]) v).length > 0) return ((float[]) v)[0];
                if (v instanceof Float) return (Float) v;
            } catch (RuntimeException e) {
                // not readable: keep looking
            }
        }
        // Vendor tags are not always listed by getKeys(); ask for the known 35mm-equivalent
        // key by name. Why this fallback exists: on the Xiaomi 14 Pro the standard metadata
        // (focal length over sensor diagonal, against the wide's) puts the telephoto at
        // 2.835x, while Xiaomi's private 35 mm-equivalent tags report 75 mm against the
        // wide's 23 mm — the 3.2x step Xiaomi's own camera shows. The guest's zoom step
        // follows that vendor figure and the stream is cropped to match (telephotoCropZoom);
        // without the tag the step and the image would disagree.
        for (String name : new String[] {"com.xiaomi.sensor.info.focalLength35mm"}) {
            try {
                CameraCharacteristics.Key<float[]> key = new CameraCharacteristics.Key<>(name, float[].class);
                float[] v = info.get(key);
                if (v != null && v.length > 0 && v[0] > 0) return v[0];
            } catch (RuntimeException e) {
                // not this vendor's tag: next
            }
        }
        return null;
    }

    /**
     * The zoom step the Camera app shows for the telephoto, relative to the wide camera: the
     * vendor's 35mm-equivalent ratio where it reports one (rounded down to 0.1, as the vendor's
     * own camera shows it), else the optical zoom. The tele step can then be a crop of the
     * lens's native image (see {@link #telephotoCropZoom}).
     */
    private static double telephotoDisplayZoom(CameraManager manager, CameraCharacteristics tele)
            throws CameraAccessException {
        double optical = telephotoOpticalZoom(manager, tele);
        double base = optical;
        Float tf35 = focalLength35mm(tele);
        CameraCharacteristics wide = wideReference(manager);
        Float wf35 = wide != null ? focalLength35mm(wide) : null;
        if (tf35 != null && wf35 != null && tf35 > 0 && wf35 > 0) base = tf35.doubleValue() / wf35.doubleValue();
        else if (optical <= 0) return 0;
        return Math.floor(base * 10 + 1e-4) / 10;
    }

    /**
     * The zoom ratio for the telephoto so its image covers the display step above: the ratio of
     * that step to the lens's native optical zoom, or null where the lens already covers it.
     */
    private static Float telephotoCropZoom(CameraManager manager, CameraCharacteristics tele)
            throws CameraAccessException {
        double optical = telephotoOpticalZoom(manager, tele);
        double display = telephotoDisplayZoom(manager, tele);
        if (optical <= 0 || display <= 0) return null;
        float crop = (float) (display / optical);
        return crop > 1.001f && crop <= 10f ? crop : null;
    }

    static Float widestZoom(CameraCharacteristics info) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null;
        android.util.Range<Float> range = info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        if (range == null || range.getLower() == null) return null;
        float lower = range.getLower();
        if (!Float.isFinite(lower) || lower <= 0f || lower >= 0.95f) return null;
        return lower;
    }

    private static final class InspectResult {
        final List<String> allIds = new ArrayList<>();
        final List<CameraModules.BackCameraInfo> backCameras = new ArrayList<>();
        final Map<String, CameraCharacteristics> characteristicsById = new HashMap<>();
        final Map<String, Size[]> sizesById = new HashMap<>();
    }

    private static boolean isLogicalMultiCamera(CameraCharacteristics info) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false;
        int[] caps = info.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (caps == null) return false;
        for (int cap : caps) {
            if (cap == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) return true;
        }
        return false;
    }

    private static InspectResult inspectBackCameras(Context context, CameraManager manager)
            throws CameraAccessException {
        InspectResult result = new InspectResult();
        for (String id : manager.getCameraIdList()) {
            result.allIds.add(id);
            CameraCharacteristics info;
            try {
                info = manager.getCameraCharacteristics(id);
            } catch (IllegalArgumentException e) {
                continue;
            }
            Integer facing = info.get(CameraCharacteristics.LENS_FACING);
            if (!Integer.valueOf(CameraCharacteristics.LENS_FACING_BACK).equals(facing)) continue;
            Size[] sizes = yuvSizes(info);
            boolean usable = sizes != null && stillSize(context, info, sizes) != null;
            result.characteristicsById.put(id, info);
            if (sizes != null) result.sizesById.put(id, sizes);

            boolean logical = isLogicalMultiCamera(info);
            List<String> physicalIds = new ArrayList<>();
            List<CameraModules.PhysicalCameraInfo> physicalInfos = new ArrayList<>();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                Set<String> pids = info.getPhysicalCameraIds();
                if (pids != null) {
                    physicalIds.addAll(pids);
                    java.util.Collections.sort(physicalIds);
                    for (String pid : physicalIds) {
                        try {
                            CameraCharacteristics pInfo = manager.getCameraCharacteristics(pid);
                            float[] pFocal = pInfo.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                            SizeF pSize = pInfo.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
                            physicalInfos.add(new CameraModules.PhysicalCameraInfo(
                                    pid,
                                    pFocal,
                                    pSize != null ? pSize.getWidth() : 0f,
                                    pSize != null ? pSize.getHeight() : 0f));
                        } catch (CameraAccessException | IllegalArgumentException | SecurityException ignored) {
                        }
                    }
                }
            }

            float[] focal = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            SizeF physicalSize = info.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
            boolean hasZoomRange = false;
            float minZoom = 0f, maxZoom = 0f;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Range<Float> range = info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
                if (range != null && range.getLower() != null && range.getUpper() != null) {
                    float lo = range.getLower(), hi = range.getUpper();
                    if (Float.isFinite(lo) && Float.isFinite(hi) && lo > 0f && hi >= lo) {
                        hasZoomRange = true;
                        minZoom = lo;
                        maxZoom = hi;
                    }
                }
            }
            Float maxDigital = info.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
            result.backCameras.add(new CameraModules.BackCameraInfo(
                    id,
                    usable,
                    logical,
                    physicalIds,
                    physicalInfos,
                    focal,
                    physicalSize != null ? physicalSize.getWidth() : 0f,
                    physicalSize != null ? physicalSize.getHeight() : 0f,
                    hasZoomRange,
                    minZoom,
                    maxZoom,
                    maxDigital != null ? maxDigital : 0f));
        }
        return result;
    }

    private static void logInventoryIfChanged(
            List<String> allIds, List<CameraModules.BackCameraInfo> backCameras, boolean force) {
        List<String> lines = CameraModules.formatInventoryLogs(allIds, backCameras);
        StringBuilder snapshot = new StringBuilder();
        for (String line : lines) snapshot.append(line).append('\n');
        String key = snapshot.toString();
        if (!force && key.equals(lastLoggedInventory)) return;
        lastLoggedInventory = key;
        for (String line : lines) Log.i(TAG, line);
    }

    static List<CameraModules.RearModule> rearModules(Context context) {
        CameraManager manager = context.getSystemService(CameraManager.class);
        if (manager == null) return java.util.Collections.emptyList();
        try {
            InspectResult inspect = inspectBackCameras(context, manager);
            return CameraModules.discoverRearModules(inspect.backCameras);
        } catch (CameraAccessException | RuntimeException e) {
            return java.util.Collections.emptyList();
        }
    }

    static boolean hasMultipleRearModules(Context context) {
        return rearModules(context).size() > 1;
    }

    static String readRearPreference(Context context) {
        android.content.SharedPreferences prefs = context.getSharedPreferences("panel", Context.MODE_PRIVATE);
        return CameraModules.effectivePreference(
                prefs.getString(REAR_MODULE, null),
                prefs.getBoolean(PREFER_WIDE, false));
    }

    private static final class Source {
        final String id;
        final CameraCharacteristics info;
        final Size[] sizes;
        final Size still;
        final Float zoom;

        Source(String id, CameraCharacteristics info, Size[] sizes, Size still, Float zoom) {
            this.id = id;
            this.info = info;
            this.sizes = sizes;
            this.still = still;
            this.zoom = zoom;
        }
    }

    // Use the same selection for fwprep's inventory and the live stream. At open, stop
    // on the requested lens. Keep the first rear source as fallback for a stale preference.
    private static CameraSelection<Source> sources(Context context, CameraManager manager,
            Request request, String fixedId) throws CameraAccessException {
        CameraSelection<Source> cameras = new CameraSelection<>(request);
        for (String id : manager.getCameraIdList()) {
            // A resumed connection cannot renegotiate sizes if a preference changed while away.
            if (fixedId != null && !fixedId.equals(id)) continue;
            CameraCharacteristics info;
            try {
                info = manager.getCameraCharacteristics(id);
            } catch (IllegalArgumentException e) {
                // This ID disappeared after getCameraIdList(). Keep any rear fallback
                // and check the remaining IDs for the requested lens.
                continue;
            }
            Integer facing = info.get(CameraCharacteristics.LENS_FACING);
            if (facing == null || (facing != CameraCharacteristics.LENS_FACING_FRONT &&
                                  facing != CameraCharacteristics.LENS_FACING_BACK)) continue;
            boolean front = facing == CameraCharacteristics.LENS_FACING_FRONT;
            Float zoom = !front && request != Request.BACK && request != Request.FRONT ? widestZoom(info) : null;
            if (!cameras.needs(front, zoom != null)) continue;
            Size[] sizes = yuvSizes(info);
            if (sizes == null) continue;
            Size still = stillSize(context, info, sizes);
            if (still == null) continue;
            cameras.add(new Source(id, info, sizes, still, zoom), front, zoom != null);
            if (cameras.complete()) break;
        }
        return cameras;
    }

    static JSONObject capabilities(Context context) throws CameraAccessException, JSONException {
        return capabilities(context, false);
    }

    /**
     * The lenses the guest's D27 profile is prepared for: the first front and back cameras, the
     * back camera at its widest zoom ratio as "Back Ultra Wide Camera" where one has that ratio
     * below 1x, and the telephoto physical camera where the phone has one and a direct open
     * proved it.
     */
    static JSONObject capabilities(Context context, boolean noUltraWide) throws CameraAccessException, JSONException {
        CameraManager manager = context.getSystemService(CameraManager.class);
        JSONObject lenses = new JSONObject();
        if (manager == null) return lenses;
        InspectResult inspect = inspectBackCameras(context, manager);
        logInventoryIfChanged(inspect.allIds, inspect.backCameras, false);
        if (teleAdvertised == null) {
            // The last verified lens survives restarts and an inconclusive rediscovery.
            String saved = context.getSharedPreferences("panel", Context.MODE_PRIVATE).getString("telephoto_ids", "");
            String rejected = context.getSharedPreferences("panel", Context.MODE_PRIVATE).getString("telephoto_rejected", "");
            if (!rejected.isEmpty()) teleRejected.addAll(java.util.Arrays.asList(rejected.split(",")));
            if (!saved.isEmpty()) {
                // A saved id can be stale (another build, a ROM change, an id reassigned
                // to a wide lens): only what is still a telephoto is kept.
                java.util.List<String> valid = new java.util.ArrayList<>();
                for (String id : saved.split(",")) {
                    if (teleRejected.contains(id)) continue; // a definite refusal is final
                    try {
                        CameraCharacteristics c = manager.getCameraCharacteristics(id);
                        Integer f = c.get(CameraCharacteristics.LENS_FACING);
                        if (f != null && f == CameraCharacteristics.LENS_FACING_BACK && yuvSizes(c) != null
                                && telephotoOpticalZoom(manager, c) > 1.4)
                            valid.add(id);
                    } catch (CameraAccessException | IllegalArgumentException e) {
                        // stale: dropped
                    }
                }
                if (!valid.isEmpty()) teleVerifiedSaved = valid;
            }
        }
        CameraSelection<Source> cameras = sources(context, manager, Request.INVENTORY, null);
        if (cameras.front != null) lenses.put("Front Camera", lens(context, cameras.front, false));
        if (cameras.back != null) lenses.put("Back Camera", lens(context, cameras.back, true));
        if (!noUltraWide && cameras.wide != null) {
            CameraCharacteristics info = cameras.wide.info;
            Size still = cameras.wide.still;
            Size video = videoSize(context, info, cameras.wide.sizes);
            float[] focal = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            Float zoom = cameras.wide.zoom;
            // The logical camera's stream at its widest zoom: its size, and a focal length
            // scaled by the ratio. Aperture, pixel size and focus are the ultra wide sensor's
            // own where Camera2 names it (the widest of the physical cameras), else left out
            // rather than taken from the wide lens.
            JSONObject wide = new JSONObject();
            wide.put("width", still.getWidth()).put("height", still.getHeight());
            if (video != null) wide.put("videoWidth", video.getWidth()).put("videoHeight", video.getHeight());
            if (focal != null && focal.length > 0) wide.put("FocalLength", focal[0] * zoom);
            wide.put("DisplayZoom", zoom);
            CameraCharacteristics ultra = widestPhysical(manager, info);
            if (ultra != null) {
                float[] uApertures = ultra.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
                SizeF uPhysical = ultra.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
                Size uPixels = ultra.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
                Float uFocus = ultra.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
                if (uPhysical != null && uPixels != null && uPixels.getWidth() > 0)
                    wide.put("PixelSize", 1000.0 * uPhysical.getWidth() / uPixels.getWidth());
                if (uApertures != null && uApertures.length > 0) wide.put("LensFNumber", uApertures[0]);
                if (uFocus != null) wide.put("hasAutoFocus", uFocus > 0);
            }
            lenses.put(ULTRA_WIDE, wide);
        }
        if (!noUltraWide && !lenses.has(ULTRA_WIDE)) {
            CameraModules.BackCameraInfo uwInfo = CameraModules.standaloneUltraWide(inspect.backCameras);
            if (uwInfo != null) {
                CameraCharacteristics uwChars = inspect.characteristicsById.get(uwInfo.id);
                Size[] uwSizes = inspect.sizesById.get(uwInfo.id);
                Size uwStill = uwChars != null && uwSizes != null ? stillSize(context, uwChars, uwSizes) : null;
                if (uwStill != null) {
                    JSONObject wide = new JSONObject();
                    wide.put("width", uwStill.getWidth()).put("height", uwStill.getHeight());
                    Size video = videoSize(context, uwChars, uwSizes);
                    if (video != null) wide.put("videoWidth", video.getWidth()).put("videoHeight", video.getHeight());
                    float[] uFocal = uwChars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                    float[] uApertures = uwChars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
                    SizeF uPhysical = uwChars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
                    Size uPixels = uwChars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
                    Float uFocus = uwChars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
                    if (uFocal != null && uFocal.length > 0) wide.put("FocalLength", uFocal[0]);
                    if (uPhysical != null && uPixels != null && uPixels.getWidth() > 0)
                        wide.put("PixelSize", 1000.0 * uPhysical.getWidth() / uPixels.getWidth());
                    if (uApertures != null && uApertures.length > 0) wide.put("LensFNumber", uApertures[0]);
                    if (uFocus != null) wide.put("hasAutoFocus", uFocus > 0);
                    CameraModules.BackCameraInfo primary = CameraModules.primaryBack(inspect.backCameras);
                    if (primary != null && primary.equiv35mmFocalLength() > 0f && uwInfo.equiv35mmFocalLength() > 0f) {
                        double dz = Math.round((uwInfo.equiv35mmFocalLength() / primary.equiv35mmFocalLength()) * 10.0) / 10.0;
                        if (dz > 0 && dz < 1.0) wide.put("DisplayZoom", dz);
                    }
                    lenses.put(ULTRA_WIDE, wide);
                }
            }
        }
        JSONObject telephoto = telephotoLens(context, manager, inspect);
        if (telephoto != null) lenses.put(TELEPHOTO, telephoto);
        if (teleVerifiedSaved != null) {
            context.getSharedPreferences("panel", Context.MODE_PRIVATE).edit()
                    .putString("telephoto_ids", String.join(",", teleVerifiedSaved))
                    .putString("telephoto_rejected", String.join(",", teleRejected)).apply();
        }
        return lenses;
    }

    private static JSONObject lens(Context context, Source source, boolean back) throws JSONException {
        CameraCharacteristics info = source.info;
        Size still = source.still;
        JSONObject lens = new JSONObject();
        lens.put("width", still.getWidth()).put("height", still.getHeight());
        Size video = videoSize(context, info, source.sizes);
        if (video != null) lens.put("videoWidth", video.getWidth()).put("videoHeight", video.getHeight());
        float[] focal = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        float[] apertures = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
        SizeF physical = info.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        Size pixels = info.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
        if (physical != null && pixels != null && pixels.getWidth() > 0)
            lens.put("PixelSize", 1000.0 * physical.getWidth() / pixels.getWidth());
        if (focal != null && focal.length > 0) lens.put("FocalLength", focal[0]);
        if (apertures != null && apertures.length > 0) lens.put("LensFNumber", apertures[0]);
        Float focus = info.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        if (focus != null) lens.put("hasAutoFocus", focus > 0);
        if (back) lens.put("DisplayZoom", 1.0);
        return lens;
    }

    /**
     * The phone's telephoto candidates, narrowest field of view first, each verified by a
     * direct open. Every enumerated back camera is a candidate (it can be opened directly),
     * plus every logical camera's physical ids on API 28+ (a physical-only id may still open
     * directly, as on Xiaomi, where the logical camera containing the telephoto is not exposed
     * to third-party apps; where it cannot, the next candidate is tried). Ranking uses the
     * sensor-normalized optical zoom, never a raw millimetre cutoff: the same focal length
     * means different fields of view on different sensor sizes.
     */
    private static List<String> telephotoCandidates(CameraManager manager) throws CameraAccessException {
        java.util.Set<String> candidates = new java.util.LinkedHashSet<>();
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics info = manager.getCameraCharacteristics(id);
            Integer facing = info.get(CameraCharacteristics.LENS_FACING);
            if (facing == null || facing != CameraCharacteristics.LENS_FACING_BACK) continue;
            candidates.add(id);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
                candidates.addAll(info.getPhysicalCameraIds());
        }
        // On Xiaomi the logical camera holding the telephoto is not exposed to third-party
        // apps, and getPhysicalCameraIds can be empty there too: probe the small numeric
        // ids as well. A candidate that is not readable or not a telephoto drops out below.
        for (int i = 0; i <= 9; i++) candidates.add(String.valueOf(i));
        List<String> ranked = new ArrayList<>();
        java.util.Map<String, Double> zooms = new java.util.HashMap<>();
        for (String id : candidates) {
            try {
                CameraCharacteristics c = manager.getCameraCharacteristics(id);
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                if (facing == null || facing != CameraCharacteristics.LENS_FACING_BACK) continue;
                if (yuvSizes(c) == null) continue;
                double zoom = telephotoOpticalZoom(manager, c);
                if (zoom > 1.4 && !teleRejected.contains(id)) {
                    zooms.put(id, zoom);
                    ranked.add(id);
                }
            } catch (CameraAccessException | IllegalArgumentException e) {
                // not readable: not this one
            }
        }
        ranked.sort((a, b) -> Double.compare(zooms.get(b), zooms.get(a)));
        // A physical-only id may be readable yet impossible to open directly. The inventory
        // advertises only sources a direct open proved (or enumerated cameras, always
        // openable); a probe that cannot answer (no permission yet, a busy camera, a timeout)
        // keeps the candidate for opening later without advertising it, so contention never
        // costs the lens for good.
        java.util.Set<String> enumerated = new java.util.HashSet<>(java.util.Arrays.asList(manager.getCameraIdList()));
        List<String> verified = new ArrayList<>();
        for (String id : ranked) {
            if (teleRejected.contains(id)) continue;
            if (enumerated.contains(id)) {
                verified.add(id);
                continue;
            }
            Boolean usable = probeOpenable(manager, id);
            if (usable == Boolean.FALSE) {
                teleRejected.add(id);
                if (teleVerifiedSaved != null)
                    teleVerifiedSaved = new ArrayList<>(teleVerifiedSaved);
                if (teleAdvertised != null)
                    teleAdvertised = new ArrayList<>(teleAdvertised);
                if (teleVerifiedSaved != null) teleVerifiedSaved.remove(id);
                if (teleAdvertised != null) teleAdvertised.remove(id);
                Log.i("iDroidCamera", "telephoto candidate " + id + " cannot be opened directly; left out");
                continue;
            }
            if (usable == Boolean.TRUE) verified.add(id);
        }
        // Only verified ids are advertised or persisted. Permission still pending means the
        // lens is not in this boot's inventory; a later discovery verifies it. Temporary
        // contention keeps the last verified list. A definite refusal is remembered, so a
        // rejected id never comes back.
        if (!verified.isEmpty() || teleVerifiedSaved == null) teleVerifiedSaved = verified;
        teleAdvertised = verified;
        if (teleAdvertised.isEmpty()) teleAdvertised = teleVerifiedSaved;
        return teleAdvertised;
    }

    /** The candidates the last discovery verified by a direct open; opening the guest's
     * camera uses this list without probing again (probing would contend with the guest). */
    private static volatile List<String> teleAdvertised;
    /** Only the verified subset is persisted, never a tentative one. */
    private static volatile List<String> teleVerifiedSaved;
    private static final java.util.Set<String> teleRejected = new java.util.HashSet<>();

    /** Whether Camera2 lets this app open the camera directly, or null where it cannot be
     * told (no permission yet, a busy camera, a timed-out probe). */
    private static Boolean probeOpenable(CameraManager manager, String id) {
        final CountDownLatch done = new CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicBoolean opened = new java.util.concurrent.atomic.AtomicBoolean(false);
        final CameraDevice[] openedDevice = new CameraDevice[1];
        try {
            manager.openCamera(id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice device) {
                    openedDevice[0] = device;
                    opened.set(true);
                    device.close();
                    done.countDown();
                }
                @Override public void onDisconnected(CameraDevice device) { device.close(); done.countDown(); }
                @Override public void onError(CameraDevice device, int error) {
                    openedDevice[0] = device;
                    device.close();
                    done.countDown();
                }
            }, probeHandler());
            if (!done.await(2, TimeUnit.SECONDS)) return null;
            if (opened.get()) return true;
            // Any Camera2 error is temporary (in use, disabled, a service restart):
            // none of them proves the id cannot open, so none is a rejection.
            return null;
        } catch (IllegalArgumentException e) {
            return false; // the platform itself refuses a direct open: definitive
        } catch (SecurityException e) {
            return null; // no camera permission yet: not a refusal
        } catch (CameraAccessException e) {
            return null; // busy or otherwise undecided: try again at the next discovery
        } catch (InterruptedException e) {
            return null;
        } finally {
            if (openedDevice[0] != null) openedDevice[0].close(); // a late open must not leak
        }
    }

    /** One looper for every probe, for the process's lifetime: a timed-out probe never
     * shuts down the thread a late open's callback still needs. */
    private static HandlerThread probeThread;

    private static synchronized Handler probeHandler() {
        if (probeThread == null) {
            probeThread = new HandlerThread("iDroidCameraProbe");
            probeThread.start();
        }
        return new Handler(probeThread.getLooper());
    }

    private static String telephotoPhysicalId(CameraManager manager) throws CameraAccessException {
        List<String> candidates = telephotoCandidates(manager);
        return candidates.isEmpty() ? null : candidates.get(0);
    }

    /**
     * The "Back Telephoto Camera" lens: prefers a directly openable telephoto physical camera
     * (e.g. Xiaomi), and falls back to the logical back camera at its optical telephoto
     * CONTROL_ZOOM_RATIO where physical ids are hidden or refused for direct open (e.g. Samsung).
     */
    private static JSONObject telephotoLens(Context context, CameraManager manager, InspectResult inspect)
            throws CameraAccessException, JSONException {
        String id = telephotoPhysicalId(manager);
        Log.i(TAG, "telephotoLens physical id=" + id);
        if (id != null) {
            CameraCharacteristics info = manager.getCameraCharacteristics(id);
            Size[] sizes = yuvSizes(info);
            if (sizes == null) return null;
            Size still = stillSize(context, info, sizes);
            if (still == null) return null;
            JSONObject lens = new JSONObject();
            lens.put("width", still.getWidth()).put("height", still.getHeight());
            Size video = videoSize(context, info, sizes);
            if (video != null) lens.put("videoWidth", video.getWidth()).put("videoHeight", video.getHeight());
            float[] focal = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            float[] apertures = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
            SizeF physical = info.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
            Size pixels = info.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
            Float focus = info.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
            if (focal != null && focal.length > 0) lens.put("FocalLength", focal[0]);
            if (apertures != null && apertures.length > 0) lens.put("LensFNumber", apertures[0]);
            if (physical != null && pixels != null && pixels.getWidth() > 0)
                lens.put("PixelSize", 1000.0 * physical.getWidth() / pixels.getWidth());
            if (focus != null) lens.put("hasAutoFocus", focus > 0);
            double display = telephotoDisplayZoom(manager, info);
            if (display > 0) lens.put("DisplayZoom", display);
            double optical = telephotoOpticalZoom(manager, info);
            if (optical > 0) lens.put("OpticalZoom", optical);
            return lens;
        }
        String telePref = Device.current(context) == Device.PHONE
                ? readRearPreference(context)
                : CameraModules.KEY_AUTO;
        CameraModules.RearModule logicalTele = CameraModules.logicalTelephotoModule(inspect.backCameras, telePref);
        if (logicalTele == null) return null;
        CameraCharacteristics info = inspect.characteristicsById.get(logicalTele.cameraId);
        Size[] sizes = inspect.sizesById.get(logicalTele.cameraId);
        if (info == null || sizes == null) return null;
        Size still = stillSize(context, info, sizes);
        if (still == null) return null;
        JSONObject lens = new JSONObject();
        lens.put("width", still.getWidth()).put("height", still.getHeight());
        Size video = videoSize(context, info, sizes);
        if (video != null) lens.put("videoWidth", video.getWidth()).put("videoHeight", video.getHeight());
        float zoom = logicalTele.zoomRatio;
        lens.put("DisplayZoom", zoom);
        lens.put("OpticalZoom", zoom);
        if (logicalTele.focalLengthMm > 0f) {
            lens.put("FocalLength", logicalTele.focalLengthMm);
        } else {
            float[] ownFocal = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            if (ownFocal != null && ownFocal.length > 0) lens.put("FocalLength", ownFocal[0] * zoom);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && logicalTele.focalLengthMm > 0f) {
            for (String pid : info.getPhysicalCameraIds()) {
                try {
                    CameraCharacteristics pInfo = manager.getCameraCharacteristics(pid);
                    float[] pf = pInfo.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                    if (pf != null && pf.length > 0 && Math.abs(pf[0] - logicalTele.focalLengthMm) < 0.05f) {
                        float[] pApertures = pInfo.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
                        SizeF pPhysical = pInfo.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
                        Size pPixels = pInfo.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
                        Float pFocus = pInfo.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
                        if (pPhysical != null && pPixels != null && pPixels.getWidth() > 0)
                            lens.put("PixelSize", 1000.0 * pPhysical.getWidth() / pPixels.getWidth());
                        if (pApertures != null && pApertures.length > 0) lens.put("LensFNumber", pApertures[0]);
                        if (pFocus != null) lens.put("hasAutoFocus", pFocus > 0);
                        break;
                    }
                } catch (CameraAccessException | IllegalArgumentException | SecurityException ignored) {
                }
            }
        }
        Log.i(TAG, "telephotoLens via logical id=" + logicalTele.cameraId
                + " zoomRatio=" + CameraModules.formatFloat(zoom));
        return lens;
    }

    /**
     * The physical camera behind a logical one with the shortest focal length, shorter than the
     * logical camera's own: its ultra wide sensor. Null where Camera2 names none (API < 28, a
     * camera that is not logical, or no physical camera wider than the logical one).
     */
    private static CameraCharacteristics widestPhysical(CameraManager manager, CameraCharacteristics logical) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null;
        float[] own = logical.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        float best = own != null && own.length > 0 ? own[0] : Float.MAX_VALUE;
        CameraCharacteristics widest = null;
        for (String id : logical.getPhysicalCameraIds()) {
            try {
                CameraCharacteristics c = manager.getCameraCharacteristics(id);
                float[] f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                if (f != null && f.length > 0 && f[0] < best) {
                    best = f[0];
                    widest = c;
                }
            } catch (CameraAccessException | IllegalArgumentException e) {
                // not readable: not this one
            }
        }
        return widest;
    }

    private static Integer scalerRotation(CameraCharacteristics info, int degrees) {
        if (degrees == 0 || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null;
        int[] modes = info.get(CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES);
        if (modes == null) return null;
        int wanted = degrees == 90 ? CaptureRequest.SCALER_ROTATE_AND_CROP_90
                : degrees == 180 ? CaptureRequest.SCALER_ROTATE_AND_CROP_180 : CaptureRequest.SCALER_ROTATE_AND_CROP_270;
        for (int mode : modes) if (mode == wanted) return mode;
        return CaptureRequest.SCALER_ROTATE_AND_CROP_NONE;
    }

    private static boolean hasZoomRange(CameraCharacteristics info) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || info == null) return false;
        Range<Float> range = info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        return range != null && range.getLower() != null && range.getUpper() != null
                && Float.isFinite(range.getLower()) && Float.isFinite(range.getUpper())
                && range.getLower() > 0f && range.getUpper() >= range.getLower();
    }

    private static boolean arrayContains(int[] values, int target) {
        if (values == null) return false;
        for (int v : values) {
            if (v == target) return true;
        }
        return false;
    }

    private static boolean supportsOis(CameraManager manager, CameraCharacteristics info) {
        if (info == null) return false;
        if (arrayContains(info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION),
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)) {
            return true;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            for (String pid : info.getPhysicalCameraIds()) {
                try {
                    CameraCharacteristics pInfo = manager.getCameraCharacteristics(pid);
                    if (arrayContains(pInfo.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION),
                            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)) {
                        return true;
                    }
                } catch (CameraAccessException | IllegalArgumentException | SecurityException ignored) {
                }
            }
        }
        return false;
    }

    private static List<CameraLensOverlay.Stop> buildLensStops(
            List<CameraModules.BackCameraInfo> backCameras, String cameraId) {
        if (backCameras == null || cameraId == null) return Collections.emptyList();
        CameraModules.BackCameraInfo primary = CameraModules.primaryBack(backCameras);
        if (primary == null || !cameraId.equals(primary.id)) return Collections.emptyList();
        List<CameraModules.RearModule> raw = CameraModules.liveZoomStops(backCameras);
        if (raw.size() < 2) return Collections.emptyList();
        List<CameraLensOverlay.Stop> out = new ArrayList<>(raw.size());
        for (CameraModules.RearModule m : raw) {
            if (m.zoomRatio == null) continue;
            float z = m.zoomRatio;
            String zoomLabel = CameraModules.formatFloat(z) + "×";
            String mmLabel = m.equiv35mm > 0 ? (m.equiv35mm + "mm") : "";
            out.add(new CameraLensOverlay.Stop(z, zoomLabel, mmLabel));
        }
        return out;
    }

    private void setLiveZoom(float targetZoom) {
        handler.post(() -> {
            if (camera == null || session == null || reader == null || activeClient == null
                    || current != activeClient || activeClient.front || !openHasZoomRange
                    || paused || closed) {
                return;
            }
            float clamped = Math.max(openMinZoom, Math.min(openMaxZoom, targetZoom));
            zoomRatio = Math.abs(clamped - 1.0f) < 0.01f ? null : clamped;
            try {
                session.setRepeatingRequest(
                        request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface(), openFps),
                        captureResultCallback(activeClient, openFps), handler);
                lensOverlay.updateActive(clamped);
                Log.i(TAG, "Camera2 live zoom: id=" + openCameraId
                        + " zoom=" + CameraModules.formatFloat(clamped));
            } catch (CameraAccessException | IllegalStateException e) {
                Log.w(TAG, "Cannot apply live zoom " + clamped, e);
            }
        });
    }

    private CaptureRequest request(int template, Surface target, int fps) throws CameraAccessException {
        CaptureRequest.Builder builder = camera.createCaptureRequest(template);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cameraRotation != null)
            builder.set(CaptureRequest.SCALER_ROTATE_AND_CROP, cameraRotation);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (zoomRatio != null) builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio);
            else if (openHasZoomRange) builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, 1.0f);
        }
        if (openSupportsOis) {
            builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON);
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
        }
        if (fps > 30) builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new Range<>(fps, fps));
        // Above 30 fps the HAL sharpens a single frame's noise into bright rims (at 30 fps it
        // sharpens a picture denoised over several frames): ask for the frame unsharpened and
        // let the guest add a mild sharpening. A still keeps the camera's own.
        if (fps > 30 && template != CameraDevice.TEMPLATE_STILL_CAPTURE)
            builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF);
        if (torchOn) builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH);
        builder.addTarget(target);
        return builder.build();
    }

    private CameraCaptureSession.CaptureCallback captureResultCallback(Client client, int fps) {
        return new CameraCaptureSession.CaptureCallback() {
            boolean answered; // camera handler only
            @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest request,
                                                    TotalCaptureResult result) {
                if (answered) return;
                answered = true;
                if (fps > 30) {
                    Integer edge = result.get(CaptureResult.EDGE_MODE);
                    boolean off = edge != null && edge == CaptureResult.EDGE_MODE_OFF;
                    openUnsharpened = off;
                    if (off) client.unsharpened = true;
                    Log.i(TAG, "camera sharpening " + (off ? "off" : "left on (" + edge + ")")
                            + " at " + fps + " fps");
                }
                String activePhys = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                        ? result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
                        : null;
                Float actualZoom = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                        ? result.get(CaptureResult.CONTROL_ZOOM_RATIO)
                        : null;
                Integer ois = result.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE);
                Integer vstab = result.get(CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE);
                Log.i(TAG, "Camera2 active: id=" + (openCameraId != null ? openCameraId : "?")
                        + " physicalId=" + (activePhys != null ? activePhys : "n/a")
                        + " zoomRatio=" + (actualZoom != null ? CameraModules.formatFloat(actualZoom) : "n/a")
                        + " ois=" + (ois != null ? ois : "n/a")
                        + " vstab=" + (vstab != null ? vstab : "n/a"));
            }
        };
    }

    private void startPreview(Client client, Source source) {
        try {
            OutputStream out = client.socket.getOutputStream();
            // A display mode that changed meanwhile would choose other sizes than the guest has.
            Size still = client.sentStill != null ? client.sentStill : source.still;
            Size preview = client.sentPreview != null ? client.sentPreview
                    : frameSize(client.wanted, copyRotation, source.sizes, previewSize(activity, source.sizes));
            if (preview == null) preview = still;
            openPreviewSize = preview;
            openStillSize = still;
            activeOut = out;
            reader = makeReader(preview, 0);
            if (!still.equals(preview))
                stillReader = makeReader(still, 1);
            try { configureSession(client); }
            catch (IllegalArgumentException e) { retryPreviewOnly(client); }
        } catch (IOException | CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            Log.w("iDroidCamera", "Preview configuration failed", e);
            // The camera went while it was being set up, or the guest's end failed.
            if (e instanceof CameraAccessException || e instanceof IllegalStateException) lose();
            else disconnect(client.socket);
        }
    }

    private void configureSession(Client client) throws CameraAccessException {
        List<Surface> targets = new ArrayList<>();
        targets.add(reader.getSurface());
        if (stillReader != null) targets.add(stillReader.getSurface());
        final int fps = client.fps;
        openFps = fps;
        CaptureRequest preview = request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface(), fps);
        final int opened = generation;
        CameraCaptureSession.StateCallback callback = new CameraCaptureSession.StateCallback() {
            @Override public void onConfigured(CameraCaptureSession configured) {
                if (opened != generation || current != client || closed || paused) {
                    configured.close();
                    return;
                }
                session = configured;
                if (client.fps != fps) {
                    try {
                        session.close();
                        session = null;
                        configureSession(client);
                    } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) { lose(); }
                    return;
                }
                try {
                    ImageReader still = stillReader != null ? stillReader : reader;
                    boolean swap = copyRotation == 90 || copyRotation == 270;
                    ByteBuffer dimensions = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
                    for (ImageReader src : new ImageReader[]{reader, still})
                        dimensions.putInt(swap ? src.getHeight() : src.getWidth()).putInt(swap ? src.getWidth() : src.getHeight());
                    if (client.sentPreview == null) {
                        client.socket.getOutputStream().write(dimensions.array());
                        client.sentCameraId = camera.getId();
                        client.sentPreview = new Size(reader.getWidth(), reader.getHeight());
                        client.sentStill = new Size(still.getWidth(), still.getHeight());
                        client.sentSwap = swap;
                    }
                    Log.i(TAG, "Camera2 " + camera.getId() + " preview " + reader.getWidth() + "x" +
                          reader.getHeight() + " still " + still.getWidth() + "x" + still.getHeight() + " copy rotation " + copyRotation
                          + " zoom " + (zoomRatio == null ? "default" : CameraModules.formatFloat(zoomRatio))
                          + (fps > 30 ? " fps " + fps : "")
                          + (client.wanted == null ? "" : " asked " + client.wanted.getWidth() + "x" + client.wanted.getHeight()));
                    // Frames are flagged unsharpened once the camera says it switched its edge
                    // enhancement off: what the first capture result of this stream reports.
                    client.unsharpened = false;
                    openUnsharpened = false;
                    configured.setRepeatingRequest(preview, captureResultCallback(client, fps), handler);
                    TorchLink.cameraStreaming(camera.getId(), torch);
                    if (openLensStops != null && !openLensStops.isEmpty() && !client.front) {
                        lensOverlay.show(openLensStops, zoomRatio != null ? zoomRatio : 1.0f);
                    } else {
                        lensOverlay.hide();
                    }
                } catch (CameraAccessException | IllegalStateException e) { lose(); }
                catch (IOException e) { disconnect(client.socket); }
            }
            @Override public void onConfigureFailed(CameraCaptureSession failed) {
                if (opened != generation || current != client || closed || paused) return;
                try { retryPreviewOnly(client); }
                catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) { disconnect(client.socket); }
            }
        };
        // The frame-rate range is a session parameter on this HAL; the same keys go in the
        // request itself too, since a template request's own defaults would override them.
        if (fps > 30 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            List<OutputConfiguration> outputs = new ArrayList<>();
            for (Surface surface : targets) outputs.add(new OutputConfiguration(surface));
            SessionConfiguration configuration = new SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR, outputs, command -> handler.post(command), callback);
            CaptureRequest.Builder parameters = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            parameters.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new Range<>(fps, fps));
            configuration.setSessionParameters(parameters.build());
            camera.createCaptureSession(configuration);
        } else {
            camera.createCaptureSession(targets, callback, handler);
        }
    }

    private void retryPreviewOnly(Client client) throws CameraAccessException {
        // A guest told of a larger still stream cannot take stills from the preview's.
        if (stillReader == null || (client.sentStill != null && !client.sentStill.equals(client.sentPreview))) {
            disconnect(client.socket);
            return;
        }
        stillReader.close();
        stillReader = null;
        openStillSize = openPreviewSize;
        configureSession(client);
    }

    private ImageReader makeReader(Size size, int tag) {
        int width = size.getWidth(), height = size.getHeight(), rotation = copyRotation;
        int payload = 1 + Long.BYTES;
        CameraYuv yuv = new CameraYuv(width, height, rotation);
        // Still capture keeps one frame in flight, so 2 buffers suffice for the still reader;
        // 4 for the preview reader's queue.
        int maxImages = tag == 1 ? 2 : 4;
        // A frame is packed while the last ones are still on their way to the guest, so each
        // needs a buffer of its own: preview keeps five (four in flight at most, about 67 ms
        // at 60 fps), which rides out the guest's short stalls without dropping. UHD frames
        // are four times larger, so they keep four (133 ms at 30 fps) to bound Java heap use.
        int slots = tag == 1 ? 1 : (long) width * height > 1920L * 1080 ? 4 : 5;
        byte[][] frames = new byte[slots][];
        ByteBuffer[] headers = new ByteBuffer[slots];
        for (int i = 0; i < slots; i++) {
            frames[i] = new byte[payload + width * height * 3 / 2];
            frames[i][0] = (byte) tag;
            headers[i] = ByteBuffer.wrap(frames[i]).order(ByteOrder.LITTLE_ENDIAN);
        }
        ImageReader images = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, maxImages);
        images.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            private int free = (1 << slots) - 1;  // buffers neither in flight nor being packed
            // What became of the frames, and what the two steps of one took. Camera handler only.
            private int taken, dropped;
            private long packNs, packMax, writeNs, writeMax, reported = SystemClock.elapsedRealtime();

            @Override public void onImageAvailable(ImageReader source) {
                final Client targetClient = activeClient;
                final OutputStream targetOut = activeOut;
                if (targetClient == null || current != targetClient || targetOut == null
                        || (source != reader && source != stillReader)) {
                    // Drain buffers cleanly while holding the camera warm between lens switches.
                    try (Image ignored = tag == 1 ? source.acquireNextImage() : source.acquireLatestImage()) {
                    } catch (IllegalStateException ignored) {}
                    return;
                }
                int slot = Integer.numberOfTrailingZeros(free);
                if (tag == 1 && slot >= slots) return;
                try (Image image = tag == 1 ? source.acquireNextImage() : source.acquireLatestImage()) {
                    // Always drain preview buffers, even while every buffer is with the sender.
                    if (image == null || slot >= slots) {
                        if (image != null && tag == 0) dropped++;
                        return;
                    }
                    retries = errors = 0;
                    free &= ~(1 << slot);
                    long start = SystemClock.elapsedRealtimeNanos();
                    headers[slot].putLong(1, image.getTimestamp());
                    Image.Plane[] planes = image.getPlanes();
                    Image.Plane y = planes[0], u = planes[1], v = planes[2];
                    yuv.copy(frames[slot], payload,
                            y.getBuffer(), y.getRowStride(), y.getPixelStride(),
                            u.getBuffer(), u.getRowStride(), u.getPixelStride(),
                            v.getBuffer(), v.getRowStride(), v.getPixelStride());
                    if (tag == 0) {
                        frames[slot][0] = 0;
                        if (targetClient.pendingPreviewShots > 0) {
                            frames[slot][0] = 1;
                            targetClient.pendingPreviewShots--;
                        }
                        // Bit 7: the camera left this frame unsharpened, for the guest to sharpen.
                        if (targetClient.unsharpened) frames[slot][0] |= 0x80;
                    }
                    taken++;
                    long took = SystemClock.elapsedRealtimeNanos() - start;
                    packNs += took;
                    if (took > packMax) packMax = took;
                }
                byte[] frame = frames[slot];
                sender.post(() -> {
                    long start = SystemClock.elapsedRealtimeNanos();
                    try { targetOut.write(frame); }
                    catch (IOException e) { disconnect(targetClient.socket); }
                    long took = SystemClock.elapsedRealtimeNanos() - start;
                    handler.post(() -> {
                        free |= 1 << slot;
                        writeNs += took;
                        if (took > writeMax) writeMax = took;
                        if (tag == 1) onImageAvailable(source);
                        report(targetClient);
                    });
                });
            }

            // Every second of a 60 fps stream, and any other second with a frame the guest never
            // got: how the frames went and which step was slow. Camera handler only.
            private void report(Client targetClient) {
                long now = SystemClock.elapsedRealtime();
                boolean watched = tag == 0 && targetClient.fps > 30;
                if ((!watched && dropped == 0) || now - reported < 1000) return;
                Log.i("iDroidCamera", "frames " + (taken + dropped) + ", dropped " + dropped
                        + ": packed in " + (taken > 0 ? packNs / taken / 1000 : 0) + " us (max " + packMax / 1000
                        + "), written in " + (taken > 0 ? writeNs / taken / 1000 : 0) + " us (max " + writeMax / 1000 + ")");
                taken = dropped = 0;
                packNs = packMax = writeNs = writeMax = 0;
                reported = now;
            }
        }, handler);
        return images;
    }

    private void captureStill(Client client) {
        if (current != client || activeClient != client || session == null) return;
        if (stillReader == null) { client.pendingPreviewShots++; return; }
        try {
            CaptureRequest shot = request(CameraDevice.TEMPLATE_STILL_CAPTURE, stillReader.getSurface(), client.fps);
            session.capture(shot, new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest req,
                                                      CaptureFailure failure) {
                    if (!paused && !lost) disconnect(client.socket);
                }
            }, handler);
        } catch (CameraAccessException | IllegalStateException e) { lose(); }
    }

    private void setTorch(boolean on) {
        handler.post(() -> {
            if (session == null) return;
            if (torchOn != on) {
                torchOn = on;
                try {
                    session.setRepeatingRequest(
                            request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface(),
                                    activeClient != null ? activeClient.fps : 30),
                            null, handler);
                } catch (CameraAccessException | IllegalStateException e) {
                    releaseCamera();  // or the reopening would undo a later request
                    lose();
                    return;
                }
            }
            TorchLink.cameraTorchSet(torch, torchOn);
        });
    }

    /** Camera handler only. The camera is gone or was not to be had: ask again shortly, and
     *  whenever Android says it is free. */
    private void lose() {
        lost = true;
        handler.removeCallbacks(retry);
        if (retries < LIMIT) handler.postDelayed(retry, 500L << retries++);
    }

    private void recover() {
        Client client = current;
        if (lost && !paused && !closed && client != null && errors < LIMIT) open(client);
    }

    private void detachClient(Client owner) {
        if (activeClient != owner) return;
        activeClient = null;
        activeOut = null;
        if (paused || closed) {
            releaseCamera();
            return;
        }
        handler.removeCallbacks(idleRelease);
        handler.postDelayed(idleRelease, WARM_HOLD_MS);
    }

    private void releaseCamera() {
        generation++;
        handler.removeCallbacks(idleRelease);
        activeClient = null;
        activeOut = null;
        openCameraId = null;
        openPreviewSize = null;
        openStillSize = null;
        openFps = 0;
        openCopyRotation = 0;
        openCameraRotation = null;
        openHasZoomRange = false;
        openSupportsOis = false;
        openMinZoom = 1.0f;
        openMaxZoom = 1.0f;
        openLensStops = null;
        openUnsharpened = false;
        lensOverlay.hide();
        torchOn = false;
        TorchLink.cameraClosed(torch);
        if (session != null) { session.close(); session = null; }
        if (camera != null) { camera.close(); camera = null; }
        if (reader != null) { reader.close(); reader = null; }
        if (stillReader != null) { stillReader.close(); stillReader = null; }
    }

    private static void disconnect(LocalSocket peer) {
        try { peer.shutdownInput(); } catch (IOException ignored) {}
        try { peer.shutdownOutput(); } catch (IOException ignored) {}
    }

    /** The activity is out of sight: let Android's camera go, but keep the guest's connection.
     *  iOS does not reconnect a stream that is cut, and its preview stayed frozen. */
    void pause() {
        paused = true;
        Log.i("iDroidCamera", "paused, " + (current != null ? "iOS connected" : "no stream"));
        releaseNow();
    }

    void resume() {
        if (!paused && !lost) return;
        paused = false;
        lost = false;
        retries = errors = 0;
        Client client = current;
        Log.i("iDroidCamera", "resumed, " + (client != null ? "iOS connected" : "no stream"));
        if (client != null) startWhenAllowed(client);
    }

    private void releaseNow() {
        if (Thread.currentThread() == thread) {
            releaseCamera();
        } else {
            CountDownLatch released = new CountDownLatch(1);
            if (handler.post(() -> {
                try { releaseCamera(); }
                finally { released.countDown(); }
            })) {
                try { released.await(1, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        }
    }

    @Override public void close() {
        Client peer;
        synchronized (this) {
            closed = true;
            peer = current;
            current = null;
            for (LocalSocket encoder : encoders) disconnect(encoder);
        }
        if (peer != null) disconnect(peer.socket);
        try { listener.close(); } catch (IOException ignored) {}
        try { bound.close(); } catch (IOException ignored) {}
        path.delete();
        CameraManager manager = activity.getSystemService(CameraManager.class);
        if (manager != null) manager.unregisterAvailabilityCallback(availability);
        releaseNow();
        lensOverlay.detach();
        thread.quitSafely();
        socketThread.quitSafely();
    }
}
