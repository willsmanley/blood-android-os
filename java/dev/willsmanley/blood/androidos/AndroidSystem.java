package dev.willsmanley.blood.androidos;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Android system action shim: haptics, OS share sheet, URL/intent launch, photo picker,
 * and runtime permission checks/requests.
 */
public final class AndroidSystem {
    public static final int REQUEST_CODE_PICK_PHOTO = 0x5B01;

    // Clamped safely below WireCodec.MAX_FIELD_BYTES so photo bytes + URI/mime/name fit inside MAX_FRAME_BYTES.
    private static final int MAX_PICKED_PHOTO_BYTES = WireCodec.MAX_FIELD_BYTES - 4096;

    private final Object pendingLock = new Object();
    private PendingPhoto pendingPhoto;
    private PendingPermissions pendingPermissions;

    private static final class PendingPhoto {
        final int maxBytes;
        final boolean includeBytes;
        final CountDownLatch latch = new CountDownLatch(1);
        volatile byte[] encodedResult;
        volatile boolean cancelled;
        volatile Throwable launchError;

        PendingPhoto(int maxBytes, boolean includeBytes) {
            this.maxBytes = maxBytes;
            this.includeBytes = includeBytes;
        }
    }

    private static final class PendingPermissions {
        final int requestCode;
        final CountDownLatch latch = new CountDownLatch(1);
        volatile byte[] encodedResult;
        volatile boolean cancelled;
        volatile Throwable launchError;

        PendingPermissions(int requestCode) {
            this.requestCode = requestCode;
        }
    }

    public byte[] handleHaptic(Context ctx, WireCodec.Reader r) {
        int tag = r.readU8();
        r.finish();

        Vibrator vibrator = getVibrator(ctx);
        if (vibrator == null || !vibrator.hasVibrator()) {
            return WireCodec.okEmpty();
        }
        if (Build.VERSION.SDK_INT >= 29) {
            int effectId;
            switch (tag) {
                case 0: // Click
                    effectId = VibrationEffect.EFFECT_CLICK;
                    break;
                case 1: // DoubleClick
                case 4: // Confirm
                    effectId = VibrationEffect.EFFECT_DOUBLE_CLICK;
                    break;
                case 2: // HeavyClick
                case 5: // Reject
                case 6: // LongPress
                    effectId = VibrationEffect.EFFECT_HEAVY_CLICK;
                    break;
                case 3: // Tick
                    effectId = VibrationEffect.EFFECT_TICK;
                    break;
                default:
                    throw new IllegalArgumentException("unknown haptic effect tag: " + tag);
            }
            vibrator.vibrate(VibrationEffect.createPredefined(effectId));
        } else {
            long ms = (tag == 3) ? 10L : (tag == 2 || tag == 5 || tag == 6) ? 40L : 20L;
            vibrator.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE));
        }
        return WireCodec.okEmpty();
    }

    public byte[] handleShare(Context ctx, Activity activity, WireCodec.Reader r) {
        String title = r.readString();
        String text = r.readString();
        String mimeType = r.readString();
        String subject = r.readString();
        r.finish();

        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType(mimeType.isEmpty() ? "text/plain" : mimeType);
        send.putExtra(Intent.EXTRA_TEXT, text);
        if (!subject.isEmpty()) {
            send.putExtra(Intent.EXTRA_SUBJECT, subject);
        }
        Intent chooser = Intent.createChooser(send, title.isEmpty() ? null : title);
        return startIntentSafely(ctx, activity, chooser);
    }

    public byte[] handleOpenUrl(Context ctx, Activity activity, WireCodec.Reader r) {
        String url = r.readString();
        r.finish();
        Uri uri = parseAllowedExternalUri(url);
        Intent view = new Intent(Intent.ACTION_VIEW, uri);
        return startIntentSafely(ctx, activity, view);
    }

    private static Uri parseAllowedExternalUri(String url) {
        if (url == null || url.isEmpty()) {
            throw new IllegalArgumentException("url cannot be empty");
        }
        Uri uri = Uri.parse(url);
        String scheme = uri.getScheme();
        if (scheme == null || scheme.isEmpty()) {
            throw new IllegalArgumentException("url must specify an allowed scheme");
        }
        String lower = scheme.toLowerCase(Locale.ROOT);
        switch (lower) {
            case "http":
            case "https":
            case "mailto":
            case "tel":
            case "geo":
            case "sms":
                return uri;
            default:
                throw new IllegalArgumentException("unsupported URL scheme: " + lower);
        }
    }

    public byte[] handlePickPhoto(Context ctx, Activity activity, WireCodec.Reader r) {
        long rawMaxBytes = Integer.toUnsignedLong(r.readU32());
        boolean includeBytes = r.readBool();
        r.finish();
        if (activity == null) {
            return WireCodec.error(WireCodec.STATUS_NOT_ATTACHED, "no foreground Activity attached");
        }

        int clampedMaxBytes = (int) Math.min(rawMaxBytes, (long) MAX_PICKED_PHOTO_BYTES);
        PendingPhoto req = new PendingPhoto(clampedMaxBytes, includeBytes);
        PendingPhoto previous;
        synchronized (pendingLock) {
            previous = pendingPhoto;
            pendingPhoto = req;
        }
        if (previous != null) {
            previous.cancelled = true;
            previous.latch.countDown();
        }

        final Intent picker;
        if (Build.VERSION.SDK_INT >= 33) {
            picker = new Intent(MediaStore.ACTION_PICK_IMAGES);
            picker.setType("image/*");
        } else {
            picker = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            picker.addCategory(Intent.CATEGORY_OPENABLE);
            picker.setType("image/*");
        }

        // Never block the Android main UI looper; deliver asynchronously via EV_PHOTO_PICKED instead.
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                activity.startActivityForResult(picker, REQUEST_CODE_PICK_PHOTO);
            } catch (Throwable t) {
                clearPendingPhoto(req);
                return mapLaunchError(t);
            }
            return WireCodec.ok(encodeEmptyPhoto());
        }

        activity.runOnUiThread(() -> {
            try {
                activity.startActivityForResult(picker, REQUEST_CODE_PICK_PHOTO);
            } catch (Throwable t) {
                req.launchError = t;
                req.latch.countDown();
            }
        });

        try {
            if (!req.latch.await(180, TimeUnit.SECONDS)) {
                return WireCodec.error(WireCodec.STATUS_CANCELLED, "photo picker timed out");
            }
            if (req.launchError != null) {
                return mapLaunchError(req.launchError);
            }
            if (req.cancelled) {
                return WireCodec.error(WireCodec.STATUS_CANCELLED, "photo picker superseded");
            }
            byte[] result = req.encodedResult;
            return WireCodec.ok(result == null ? encodeEmptyPhoto() : result);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return WireCodec.error(WireCodec.STATUS_CANCELLED, "photo picker interrupted");
        } finally {
            clearPendingPhoto(req);
        }
    }

    public byte[] handleCheckPermission(Context ctx, Activity activity, WireCodec.Reader r) {
        String permission = r.readString();
        r.finish();
        if (permission.isEmpty()) {
            throw new IllegalArgumentException("permission cannot be empty");
        }
        int statusTag;
        if (ctx.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) {
            statusTag = 0; // Granted
        } else {
            statusTag = 1; // Denied
        }
        WireCodec.Writer w = new WireCodec.Writer(1);
        w.writeU8(statusTag);
        return WireCodec.ok(w.toByteArray());
    }

    public byte[] handleRequestPermissions(Activity activity, WireCodec.Reader r) {
        int requestCode = r.readI32();
        int count = r.readU32();
        if (count <= 0 || count > 256) {
            throw new IllegalArgumentException("invalid permission count: " + count);
        }
        String[] perms = new String[count];
        for (int i = 0; i < count; i++) {
            perms[i] = r.readString();
        }
        r.finish();

        if (activity == null) {
            return WireCodec.error(WireCodec.STATUS_NOT_ATTACHED, "no foreground Activity attached");
        }

        PendingPermissions req = new PendingPermissions(requestCode);
        PendingPermissions previous;
        synchronized (pendingLock) {
            previous = pendingPermissions;
            pendingPermissions = req;
        }
        if (previous != null) {
            previous.cancelled = true;
            previous.latch.countDown();
        }

        // On the main thread, avoid deadlock; caller receives EV_PERMISSION_RESULT via poll_event().
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                activity.requestPermissions(perms, requestCode);
            } catch (Throwable t) {
                clearPendingPermissions(req);
                return mapLaunchError(t);
            }
            WireCodec.Writer w = new WireCodec.Writer(8);
            w.writeI32(requestCode);
            w.writeU32(0);
            return WireCodec.ok(w.toByteArray());
        }

        activity.runOnUiThread(() -> {
            try {
                activity.requestPermissions(perms, requestCode);
            } catch (Throwable t) {
                req.launchError = t;
                req.latch.countDown();
            }
        });

        try {
            if (!req.latch.await(180, TimeUnit.SECONDS)) {
                return WireCodec.error(WireCodec.STATUS_CANCELLED, "permission request timed out");
            }
            if (req.launchError != null) {
                return mapLaunchError(req.launchError);
            }
            if (req.cancelled) {
                return WireCodec.error(WireCodec.STATUS_CANCELLED, "permission request superseded");
            }
            byte[] result = req.encodedResult;
            if (result == null) {
                WireCodec.Writer w = new WireCodec.Writer(8);
                w.writeI32(requestCode);
                w.writeU32(0);
                result = w.toByteArray();
            }
            return WireCodec.ok(result);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return WireCodec.error(WireCodec.STATUS_CANCELLED, "permission request interrupted");
        } finally {
            clearPendingPermissions(req);
        }
    }

    public boolean onRequestPermissionsResult(
        Activity activity,
        int requestCode,
        String[] permissions,
        int[] grantResults
    ) {
        PendingPermissions pending;
        synchronized (pendingLock) {
            pending = pendingPermissions;
            if (pending != null && pending.requestCode == requestCode) {
                pendingPermissions = null;
            } else {
                pending = null;
            }
        }

        byte[] encoded = null;
        try {
            int n = (permissions == null || grantResults == null)
                ? 0
                : Math.min(permissions.length, grantResults.length);

            WireCodec.Writer w = new WireCodec.Writer(16 + Math.min(n, 64) * 32);
            w.writeI32(requestCode);
            w.writeU32(n);
            for (int i = 0; i < n; i++) {
                String perm = permissions[i] == null ? "" : permissions[i];
                int statusTag;
                if (grantResults[i] == PackageManager.PERMISSION_GRANTED) {
                    statusTag = 0; // Granted
                } else if (activity != null && !activity.shouldShowRequestPermissionRationale(perm)) {
                    statusTag = 2; // PermanentlyDenied
                } else {
                    statusTag = 1; // Denied
                }
                w.writeString(perm);
                w.writeU8(statusTag);
            }
            encoded = w.toByteArray();
            AndroidOsHost.pushEvent(WireCodec.EV_PERMISSION_RESULT, encoded);
            return pending != null;
        } finally {
            if (pending != null) {
                pending.encodedResult = encoded;
                pending.latch.countDown();
            }
        }
    }

    public boolean onActivityResult(Context ctx, int requestCode, int resultCode, Intent data) {
        if (requestCode != REQUEST_CODE_PICK_PHOTO) {
            return false;
        }
        PendingPhoto pending;
        synchronized (pendingLock) {
            pending = pendingPhoto;
            pendingPhoto = null;
        }

        byte[] encoded = encodeEmptyPhoto();
        try {
            if (resultCode == Activity.RESULT_OK && data != null && data.getData() != null && ctx != null) {
                int maxBytes = (pending != null) ? pending.maxBytes : MAX_PICKED_PHOTO_BYTES;
                boolean includeBytes = (pending == null) || pending.includeBytes;
                encoded = readPickedPhoto(ctx, data.getData(), maxBytes, includeBytes);
            }
            AndroidOsHost.pushEvent(WireCodec.EV_PHOTO_PICKED, encoded);
        } catch (Throwable ignored) {
            encoded = encodeEmptyPhoto();
        } finally {
            if (pending != null) {
                pending.encodedResult = encoded;
                pending.latch.countDown();
            }
        }
        return true;
    }

    private void clearPendingPhoto(PendingPhoto req) {
        synchronized (pendingLock) {
            if (pendingPhoto == req) {
                pendingPhoto = null;
            }
        }
    }

    private void clearPendingPermissions(PendingPermissions req) {
        synchronized (pendingLock) {
            if (pendingPermissions == req) {
                pendingPermissions = null;
            }
        }
    }

    private static byte[] readPickedPhoto(
        Context ctx,
        Uri uri,
        int maxBytes,
        boolean includeBytes
    ) {
        int clampedMax = Math.max(0, Math.min(maxBytes, MAX_PICKED_PHOTO_BYTES));
        ContentResolver resolver = ctx.getContentResolver();
        String mime = resolver.getType(uri);
        if (mime == null) mime = "application/octet-stream";

        String displayName = "";
        try (Cursor cursor = resolver.query(
            uri,
            new String[] { OpenableColumns.DISPLAY_NAME },
            null,
            null,
            null
        )) {
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0 && !cursor.isNull(idx)) {
                    displayName = cursor.getString(idx);
                }
            }
        } catch (Throwable ignored) {
            // Keep empty displayName if provider rejects column projection.
        }

        byte[] payloadBytes = new byte[0];
        if (includeBytes && clampedMax > 0) {
            try (InputStream in = resolver.openInputStream(uri)) {
                if (in != null) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(clampedMax, 65536));
                    byte[] buf = new byte[8192];
                    int total = 0;
                    int read;
                    while (total < clampedMax
                        && (read = in.read(buf, 0, Math.min(buf.length, clampedMax - total))) > 0) {
                        out.write(buf, 0, read);
                        total += read;
                    }
                    payloadBytes = out.toByteArray();
                }
            } catch (Throwable ignored) {
                payloadBytes = new byte[0];
            }
        }

        WireCodec.Writer w = new WireCodec.Writer(Math.min(64 + payloadBytes.length, 65536));
        w.writeBool(true);
        w.writeString(uri.toString());
        w.writeString(mime);
        w.writeString(displayName == null ? "" : displayName);
        w.writeBytes(payloadBytes);
        return w.toByteArray();
    }

    private static byte[] encodeEmptyPhoto() {
        WireCodec.Writer w = new WireCodec.Writer(1);
        w.writeBool(false);
        return w.toByteArray();
    }

    private static byte[] startIntentSafely(Context ctx, Activity activity, Intent intent) {
        if (activity != null) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                try {
                    activity.startActivity(intent);
                    return WireCodec.okEmpty();
                } catch (Throwable t) {
                    return mapLaunchError(t);
                }
            }
            CountDownLatch latch = new CountDownLatch(1);
            AtomicReference<Throwable> errRef = new AtomicReference<>();
            activity.runOnUiThread(() -> {
                try {
                    activity.startActivity(intent);
                } catch (Throwable t) {
                    errRef.set(t);
                } finally {
                    latch.countDown();
                }
            });
            try {
                if (!latch.await(10, TimeUnit.SECONDS)) {
                    return WireCodec.error(WireCodec.STATUS_HOST_ERROR, "UI launch timed out");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return WireCodec.error(WireCodec.STATUS_CANCELLED, "UI launch interrupted");
            }
            Throwable err = errRef.get();
            return (err == null) ? WireCodec.okEmpty() : mapLaunchError(err);
        }

        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(intent);
            return WireCodec.okEmpty();
        } catch (Throwable t) {
            return mapLaunchError(t);
        }
    }

    static byte[] mapLaunchError(Throwable t) {
        if (t instanceof SecurityException) {
            return WireCodec.error(WireCodec.STATUS_PERMISSION_DENIED, t.getMessage());
        }
        if (t instanceof ActivityNotFoundException) {
            return WireCodec.error(WireCodec.STATUS_UNAVAILABLE, "no Android activity handles this intent");
        }
        String msg = t.getMessage();
        return WireCodec.error(
            WireCodec.STATUS_HOST_ERROR,
            (msg == null || msg.isEmpty()) ? t.getClass().getSimpleName() : msg
        );
    }

    @SuppressWarnings("deprecation")
    private static Vibrator getVibrator(Context ctx) {
        if (Build.VERSION.SDK_INT >= 31) {
            VibratorManager vm = (VibratorManager) ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
            return vm != null ? vm.getDefaultVibrator() : null;
        }
        return (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
    }
}
