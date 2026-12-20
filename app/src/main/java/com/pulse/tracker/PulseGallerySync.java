package com.pulse.tracker;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.Size;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

public class PulseGallerySync {

    private static final String KEY_SYNCED_MEDIA_IDS = "pulse_synced_gallery_ids_v1";
    private static final long SEVEN_DAYS_MS = 7L * 24L * 60L * 60L * 1000L;
    private static final int MAX_BATCH_PER_TICK = 4;
    private static final int MAX_PHOTO_DIM = 640;
    private static final int MAX_VIDEO_THUMB_DIM = 480;
    private static final int JPEG_QUALITY = 65;

    public static JSONArray collectNextUnsyncedBatch(Context ctx, SharedPreferences prefs) {
        JSONArray batch = new JSONArray();
        if (ctx == null || prefs == null) return batch;
        if (!Android16PermissionEngine.hasGalleryAccess(ctx)) return batch;

        Set<String> synced = new HashSet<>(prefs.getStringSet(KEY_SYNCED_MEDIA_IDS, new HashSet<String>()));
        long sevenDaysAgoSec = (System.currentTimeMillis() - SEVEN_DAYS_MS) / 1000L;
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault());

        // 1. Collect unsynced recent photos (last 7 days to current second)
        collectImages(ctx, synced, sevenDaysAgoSec, sdf, batch);

        // 2. Collect unsynced recent videos (thumbnail + duration + metadata)
        if (batch.length() < MAX_BATCH_PER_TICK) {
            collectVideos(ctx, synced, sevenDaysAgoSec, sdf, batch);
        }

        return batch;
    }

    public static void markBatchSynced(SharedPreferences prefs, JSONArray deliveredBatch) {
        if (prefs == null || deliveredBatch == null || deliveredBatch.length() == 0) return;
        Set<String> synced = new HashSet<>(prefs.getStringSet(KEY_SYNCED_MEDIA_IDS, new HashSet<String>()));
        for (int i = 0; i < deliveredBatch.length(); i++) {
            JSONObject obj = deliveredBatch.optJSONObject(i);
            if (obj != null) {
                String id = obj.optString("mediaId", "");
                if (!id.isEmpty()) synced.add(id);
            }
        }
        if (synced.size() > 1200) {
            Set<String> trimmed = new HashSet<>();
            int c = 0;
            for (String s : synced) {
                trimmed.add(s);
                if (++c >= 900) break;
            }
            synced = trimmed;
        }
        prefs.edit().putStringSet(KEY_SYNCED_MEDIA_IDS, synced).apply();
    }

    private static void collectImages(Context ctx, Set<String> synced, long minAddedSec, SimpleDateFormat sdf, JSONArray out) {
        ContentResolver cr = ctx.getContentResolver();
        String[] proj = new String[]{
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
                MediaStore.Images.Media.SIZE,
                MediaStore.Images.Media.DATE_TAKEN,
                MediaStore.Images.Media.DATE_ADDED
        };

        try (Cursor c = cr.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                proj,
                MediaStore.Images.Media.DATE_ADDED + " >= ?",
                new String[]{String.valueOf(minAddedSec)},
                MediaStore.Images.Media.DATE_ADDED + " DESC"
        )) {
            if (c == null) return;
            while (c.moveToNext() && out.length() < MAX_BATCH_PER_TICK) {
                long rawId = c.getLong(0);
                String mediaId = "IMG_" + rawId;
                if (synced.contains(mediaId)) continue;

                String name = safeStr(c.getString(1), mediaId + ".jpg");
                String folder = safeStr(c.getString(2), "Camera");
                long sizeBytes = c.getLong(3);
                long dateTakenMs = c.getLong(4);
                long dateAddedSec = c.getLong(5);
                long tsMs = dateTakenMs > 0L ? dateTakenMs : (dateAddedSec * 1000L);

                Uri contentUri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, rawId);
                String b64 = decodeImageToBase64(cr, contentUri, MAX_PHOTO_DIM);
                if (b64 == null || b64.isEmpty()) continue;

                JSONObject item = new JSONObject();
                item.put("mediaId", mediaId);
                item.put("mediaType", "Photo");
                item.put("fileName", name);
                item.put("folder", folder);
                item.put("durationSec", 0);
                item.put("sizeKb", Math.round(sizeBytes / 1024.0));
                item.put("takenAt", sdf.format(new Date(tsMs)));
                item.put("thumbBase64", b64);
                out.put(item);
            }
        } catch (Throwable ignored) {}
    }

    private static void collectVideos(Context ctx, Set<String> synced, long minAddedSec, SimpleDateFormat sdf, JSONArray out) {
        ContentResolver cr = ctx.getContentResolver();
        String[] proj = new String[]{
                MediaStore.Video.Media._ID,
                MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
                MediaStore.Video.Media.DURATION,
                MediaStore.Video.Media.SIZE,
                MediaStore.Video.Media.DATE_TAKEN,
                MediaStore.Video.Media.DATE_ADDED
        };

        try (Cursor c = cr.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                proj,
                MediaStore.Video.Media.DATE_ADDED + " >= ?",
                new String[]{String.valueOf(minAddedSec)},
                MediaStore.Video.Media.DATE_ADDED + " DESC"
        )) {
            if (c == null) return;
            while (c.moveToNext() && out.length() < MAX_BATCH_PER_TICK) {
                long rawId = c.getLong(0);
                String mediaId = "VID_" + rawId;
                if (synced.contains(mediaId)) continue;

                String name = safeStr(c.getString(1), mediaId + ".mp4");
                String folder = safeStr(c.getString(2), "Videos");
                long durMs = c.getLong(3);
                long sizeBytes = c.getLong(4);
                long dateTakenMs = c.getLong(5);
                long dateAddedSec = c.getLong(6);
                long tsMs = dateTakenMs > 0L ? dateTakenMs : (dateAddedSec * 1000L);

                Uri contentUri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, rawId);
                String b64 = decodeVideoThumbToBase64(ctx, cr, contentUri, MAX_VIDEO_THUMB_DIM);
                if (b64 == null) b64 = "";

                JSONObject item = new JSONObject();
                item.put("mediaId", mediaId);
                item.put("mediaType", "Video");
                item.put("fileName", name);
                item.put("folder", folder);
                item.put("durationSec", Math.round(durMs / 1000.0));
                item.put("sizeKb", Math.round(sizeBytes / 1024.0));
                item.put("takenAt", sdf.format(new Date(tsMs)));
                item.put("thumbBase64", b64);
                out.put(item);
            }
        } catch (Throwable ignored) {}
    }

    private static String decodeImageToBase64(ContentResolver cr, Uri uri, int maxDim) {
        Bitmap bmp = null;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    bmp = cr.loadThumbnail(uri, new Size(maxDim, maxDim), null);
                } catch (Throwable ignored) {}
            }
            if (bmp == null) {
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                try (InputStream is1 = cr.openInputStream(uri)) {
                    if (is1 != null) BitmapFactory.decodeStream(is1, null, bounds);
                }
                int sample = 1;
                int maxSide = Math.max(bounds.outWidth, bounds.outHeight);
                while (maxSide > 0 && (maxSide / sample) > maxDim * 2) {
                    sample *= 2;
                }
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inSampleSize = sample;
                try (InputStream is2 = cr.openInputStream(uri)) {
                    if (is2 != null) bmp = BitmapFactory.decodeStream(is2, null, opts);
                }
            }
            return bitmapToBase64Jpeg(bmp, maxDim);
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (bmp != null && !bmp.isRecycled()) bmp.recycle();
        }
    }

    private static String decodeVideoThumbToBase64(Context ctx, ContentResolver cr, Uri uri, int maxDim) {
        Bitmap bmp = null;
        MediaMetadataRetriever mmr = null;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    bmp = cr.loadThumbnail(uri, new Size(maxDim, maxDim), null);
                } catch (Throwable ignored) {}
            }
            if (bmp == null) {
                mmr = new MediaMetadataRetriever();
                mmr.setDataSource(ctx, uri);
                bmp = mmr.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            }
            return bitmapToBase64Jpeg(bmp, maxDim);
        } catch (Throwable ignored) {
            return "";
        } finally {
            if (mmr != null) {
                try { mmr.release(); } catch (Throwable ignored) {}
            }
            if (bmp != null && !bmp.isRecycled()) bmp.recycle();
        }
    }

    private static String bitmapToBase64Jpeg(Bitmap src, int maxDim) {
        if (src == null) return null;
        Bitmap scaled = src;
        try {
            int w = src.getWidth();
            int h = src.getHeight();
            if (w > maxDim || h > maxDim) {
                float ratio = Math.min((float) maxDim / w, (float) maxDim / h);
                int nw = Math.max(1, Math.round(w * ratio));
                int nh = Math.max(1, Math.round(h * ratio));
                scaled = Bitmap.createScaledBitmap(src, nw, nh, true);
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, baos);
            byte[] bytes = baos.toByteArray();
            return Base64.encodeToString(bytes, Base64.NO_WRAP);
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (scaled != null && scaled != src && !scaled.isRecycled()) {
                scaled.recycle();
            }
        }
    }

    private static String safeStr(String s, String fallback) {
        return (s != null && !s.trim().isEmpty()) ? s.trim() : fallback;
    }
}

