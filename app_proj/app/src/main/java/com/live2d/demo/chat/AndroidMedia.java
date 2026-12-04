package com.live2d.demo.chat;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.pdf.PdfRenderer;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.os.ParcelFileDescriptor;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * 안드로이드 전용 미디어 변환: 영상 프레임·소리, PDF 쪽 이미지, 미리보기 썸네일.
 * 큰 파일에서도 메모리가 터지지 않게 비트맵을 바로 줄이고, 쓰고 나면 즉시 해제한다.
 */
public class AndroidMedia implements Attachments.MediaDecoder {
    private static final int MAX_SIDE = 1024;        // 모델에 보내는 이미지의 긴 변(작을수록 빠르고 싸다)

    @Override public String videoAudioMime() { return "audio/mp4"; }

    // ---------------------------------------------------------------- 공통
    static byte[] jpeg(Bitmap b, int quality) {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.JPEG, quality, bo);
        return bo.toByteArray();
    }

    static Bitmap fit(Bitmap src, int maxSide) {
        int w = src.getWidth(), h = src.getHeight();
        if (Math.max(w, h) <= maxSide) return src;
        float k = maxSide / (float) Math.max(w, h);
        Bitmap out = Bitmap.createScaledBitmap(src, Math.max(1, Math.round(w * k)), Math.max(1, Math.round(h * k)), true);
        if (out != src) src.recycle();
        return out;
    }

    // ---------------------------------------------------------------- 영상 프레임
    @Override public List<byte[]> videoFrames(File video, int max) throws Exception {
        List<byte[]> out = new ArrayList<>();
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(video.getAbsolutePath());
            String d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            long durUs = (d == null ? 0 : Long.parseLong(d)) * 1000L;
            int n = Math.max(1, max);
            for (int i = 0; i < n; i++) {
                // 가운데 지점들에서 뽑는다(맨 처음·맨 끝의 검은 화면을 피한다)
                long t = durUs <= 0 ? 0 : (long) ((i + 0.5) / n * durUs);
                Bitmap b = r.getFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                if (b == null) b = r.getFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST);
                if (b == null) continue;
                b = fit(b, MAX_SIDE);
                out.add(jpeg(b, 80));
                b.recycle();
            }
        } finally {
            try { r.release(); } catch (Exception ignore) { }
        }
        return out;
    }

    // ---------------------------------------------------------------- 영상 소리 (재인코딩 없이 오디오 트랙만 m4a 로)
    @Override public byte[] videoAudio(File video) throws Exception {
        MediaExtractor ex = new MediaExtractor();
        File tmp = File.createTempFile("vaudio", ".m4a", video.getParentFile());
        MediaMuxer mux = null;
        try {
            ex.setDataSource(video.getAbsolutePath());
            int track = -1;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                String mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) { track = i; break; }
            }
            if (track < 0) return null;                                     // 소리 없는 영상
            MediaFormat fmt = ex.getTrackFormat(track);
            String mime = fmt.getString(MediaFormat.KEY_MIME);
            if (!"audio/mp4a-latm".equals(mime)) return null;               // m4a 에 담을 수 있는 AAC 만(그 밖은 소리 생략, 프레임만 보냄)
            ex.selectTrack(track);
            mux = new MediaMuxer(tmp.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int outTrack = mux.addTrack(fmt);
            mux.start();
            ByteBuffer buf = ByteBuffer.allocate(1 << 20);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long limitUs = 120L * 1000 * 1000;                              // 앞 120초만
            for (;;) {
                buf.clear();
                int size = ex.readSampleData(buf, 0);
                if (size < 0) break;
                long t = ex.getSampleTime();
                if (t > limitUs) break;
                info.offset = 0; info.size = size; info.presentationTimeUs = t;
                info.flags = (ex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                mux.writeSampleData(outTrack, buf, info);
                ex.advance();
            }
            mux.stop();
            mux.release();
            mux = null;
            return java.nio.file.Files.readAllBytes(tmp.toPath());
        } finally {
            try { if (mux != null) mux.release(); } catch (Exception ignore) { }
            try { ex.release(); } catch (Exception ignore) { }
            tmp.delete();
        }
    }

    // ---------------------------------------------------------------- PDF 쪽 이미지
    @Override public List<byte[]> pdfPages(File pdf, int max) throws Exception {
        List<byte[]> out = new ArrayList<>();
        ParcelFileDescriptor fd = ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY);
        PdfRenderer pr = null;
        try {
            pr = new PdfRenderer(fd);
            int n = Math.min(pr.getPageCount(), Math.max(1, max));
            for (int i = 0; i < n; i++) {
                PdfRenderer.Page p = pr.openPage(i);
                try {
                    float k = MAX_SIDE / (float) Math.max(p.getWidth(), p.getHeight());
                    k = Math.max(k, 1.0f);                                  // 글자가 읽히도록 최소 1배(72dpi) 이상
                    int w = Math.max(1, Math.round(p.getWidth() * k)), h = Math.max(1, Math.round(p.getHeight() * k));
                    Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                    b.eraseColor(Color.WHITE);                              // 투명 배경이면 JPEG 에서 검게 나온다
                    p.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                    out.add(jpeg(b, 85));
                    b.recycle();
                } finally {
                    p.close();
                }
            }
        } finally {
            try { if (pr != null) pr.close(); } catch (Exception ignore) { }
            try { fd.close(); } catch (Exception ignore) { }
        }
        return out;
    }

    // ---------------------------------------------------------------- 미리보기 썸네일
    @Override public byte[] thumbnail(File f, String kind, int size) throws Exception {
        Bitmap b = null;
        try {
            String ext = FileReader.ext(f.getName());
            if (kind.equals("image")) {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(f.getAbsolutePath(), o);
                int s = 1;
                while (Math.max(o.outWidth, o.outHeight) / (s * 2) >= size) s *= 2;      // 큰 사진도 메모리 걱정 없이 줄여서 읽는다
                o = new BitmapFactory.Options();
                o.inSampleSize = s;
                b = BitmapFactory.decodeFile(f.getAbsolutePath(), o);
            } else if (kind.equals("video")) {
                MediaMetadataRetriever r = new MediaMetadataRetriever();
                try { r.setDataSource(f.getAbsolutePath()); b = r.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC); }
                finally { try { r.release(); } catch (Exception ignore) { } }
            } else if (ext.equals("pdf")) {
                List<byte[]> pg = pdfPages(f, 1);
                if (!pg.isEmpty()) b = BitmapFactory.decodeByteArray(pg.get(0), 0, pg.get(0).length);
            }
            if (b == null) b = icon(ext.isEmpty() ? "?" : ext.toUpperCase(java.util.Locale.ROOT), kind, size);
            else b = fit(b, size);
            byte[] out = jpeg(b, 82);
            b.recycle();
            return out;
        } catch (Throwable e) {
            if (b != null) b.recycle();
            Bitmap ic = icon(FileReader.ext(f.getName()).toUpperCase(java.util.Locale.ROOT), kind, size);
            byte[] out = jpeg(ic, 82);
            ic.recycle();
            return out;
        }
    }

    /** 이미지로 보여 줄 수 없는 파일(문서·압축·소리 등)의 아이콘 대신 쓰는 그림: 종류 색 바탕에 확장자. */
    static Bitmap icon(String label, String kind, int size) {
        int bg;
        switch (kind) {
            case "audio": bg = Color.parseColor("#7C5CBF"); break;
            case "video": bg = Color.parseColor("#C0563F"); break;
            case "image": bg = Color.parseColor("#3F8F6B"); break;
            default: bg = Color.parseColor("#4A6FA5");
        }
        Bitmap b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        c.drawColor(bg);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.WHITE);
        p.setTextAlign(Paint.Align.CENTER);
        p.setFakeBoldText(true);
        String t = label.length() > 5 ? label.substring(0, 5) : label;
        p.setTextSize(size * (t.length() <= 3 ? 0.30f : 0.22f));
        Rect r = new Rect();
        p.getTextBounds(t, 0, t.length(), r);
        c.drawText(t, size / 2f, size / 2f + r.height() / 2f, p);
        return b;
    }
}
