package com.film2media.tv;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Minimal client for the Google Lens "crupload" protobuf endpoint (the one Chrome's Lens
 * overlay uses). Only the few fields needed to upload an image and read its text are
 * implemented, with a hand-written protobuf encoder/decoder (no dependencies).
 */
public final class LensOcr {

    static final String ENDPOINT = "https://lensfrontend-pa.googleapis.com/v1/crupload";
    static final String API_KEY = "AIzaSyDr2UxVnv_U85AbhhY8XSHSIavUW0DC-sY";
    static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    private LensOcr() {
    }

    // ---------- protobuf encoding ----------

    private static void varint(ByteArrayOutputStream o, long v) {
        while ((v & ~0x7FL) != 0) {
            o.write((int) ((v & 0x7F) | 0x80));
            v >>>= 7;
        }
        o.write((int) v);
    }

    private static void tag(ByteArrayOutputStream o, int field, int wire) {
        varint(o, ((long) field << 3) | wire);
    }

    private static void varintField(ByteArrayOutputStream o, int field, long v) {
        tag(o, field, 0);
        varint(o, v);
    }

    private static void bytesField(ByteArrayOutputStream o, int field, byte[] payload) {
        tag(o, field, 2);
        varint(o, payload.length);
        o.write(payload, 0, payload.length);
    }

    private static void stringField(ByteArrayOutputStream o, int field, String s) {
        bytesField(o, field, s.getBytes(StandardCharsets.UTF_8));
    }

    public static byte[] buildRequest(byte[] image, int width, int height, String lang, long uuid) {
        ByteArrayOutputStream locale = new ByteArrayOutputStream();
        stringField(locale, 1, lang);
        stringField(locale, 2, "US");
        stringField(locale, 3, "America/New_York");

        ByteArrayOutputStream client = new ByteArrayOutputStream();
        varintField(client, 1, 3);   // platform = WEB
        varintField(client, 2, 4);   // surface = CHROMIUM
        bytesField(client, 4, locale.toByteArray());

        ByteArrayOutputStream rid = new ByteArrayOutputStream();
        varintField(rid, 1, uuid);
        varintField(rid, 2, 1);
        varintField(rid, 3, 1);

        ByteArrayOutputStream ctx = new ByteArrayOutputStream();
        bytesField(ctx, 3, rid.toByteArray());
        bytesField(ctx, 4, client.toByteArray());

        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        bytesField(payload, 1, image);

        ByteArrayOutputStream meta = new ByteArrayOutputStream();
        varintField(meta, 1, width);
        varintField(meta, 2, height);

        ByteArrayOutputStream imageData = new ByteArrayOutputStream();
        bytesField(imageData, 1, payload.toByteArray());
        bytesField(imageData, 3, meta.toByteArray());

        ByteArrayOutputStream objects = new ByteArrayOutputStream();
        bytesField(objects, 1, ctx.toByteArray());
        bytesField(objects, 3, imageData.toByteArray());

        ByteArrayOutputStream req = new ByteArrayOutputStream();
        bytesField(req, 1, objects.toByteArray());
        return req.toByteArray();
    }

    // ---------- protobuf decoding ----------

    private static final class Field {
        int num;
        int wire;
        long v;
        byte[] b;
    }

    private static List<Field> parse(byte[] buf) {
        List<Field> out = new ArrayList<>();
        int[] p = {0};
        try {
            while (p[0] < buf.length) {
                long key = readVarint(buf, p);
                Field f = new Field();
                f.num = (int) (key >>> 3);
                f.wire = (int) (key & 7);
                switch (f.wire) {
                    case 0:
                        f.v = readVarint(buf, p);
                        break;
                    case 1:
                        p[0] += 8;
                        break;
                    case 2: {
                        int len = (int) readVarint(buf, p);
                        if (len < 0 || p[0] + len > buf.length) return out;
                        byte[] sub = new byte[len];
                        System.arraycopy(buf, p[0], sub, 0, len);
                        p[0] += len;
                        f.b = sub;
                        break;
                    }
                    case 5:
                        p[0] += 4;
                        break;
                    default:
                        return out;
                }
                out.add(f);
            }
        } catch (RuntimeException e) {
            // truncated message: return what we have
        }
        return out;
    }

    private static long readVarint(byte[] buf, int[] p) {
        long r = 0;
        int shift = 0;
        while (true) {
            int b = buf[p[0]++] & 0xFF;
            r |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return r;
            shift += 7;
            if (shift > 63) throw new IllegalStateException("varint too long");
        }
    }

    private static List<byte[]> all(byte[] msg, int num) {
        List<byte[]> out = new ArrayList<>();
        if (msg == null) return out;
        for (Field f : parse(msg)) {
            if (f.num == num && f.wire == 2 && f.b != null) out.add(f.b);
        }
        return out;
    }

    private static byte[] first(byte[] msg, int num) {
        List<byte[]> l = all(msg, num);
        return l.isEmpty() ? null : l.get(0);
    }

    /** Returns the recognised text (paragraphs separated by newlines), or "" if none. */
    public static String parseResponse(byte[] resp) {
        byte[] objects = first(resp, 2);
        byte[] text = first(objects, 3);
        byte[] layout = first(text, 1);
        StringBuilder sb = new StringBuilder();
        for (byte[] para : all(layout, 1)) {
            StringBuilder ps = new StringBuilder();
            for (byte[] line : all(para, 2)) {
                StringBuilder ls = new StringBuilder();
                for (byte[] word : all(line, 1)) {
                    byte[] t = first(word, 2);
                    byte[] sep = first(word, 3);
                    if (t != null) ls.append(new String(t, StandardCharsets.UTF_8));
                    if (sep != null) ls.append(new String(sep, StandardCharsets.UTF_8));
                }
                if (ps.length() > 0) ps.append('\n');
                ps.append(ls.toString().trim());
            }
            if (sb.length() > 0) sb.append('\n');
            sb.append(ps);
        }
        return sb.toString().trim();
    }

    // ---------- network ----------

    public static String ocr(byte[] image, int width, int height, String lang) throws IOException {
        long uuid = new Random().nextLong() & Long.MAX_VALUE;
        byte[] body = buildRequest(image, width, height, lang, uuid);
        HttpURLConnection c = (HttpURLConnection) new URL(ENDPOINT).openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/x-protobuf");
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("X-Goog-Api-Key", API_KEY);
        c.setFixedLengthStreamingMode(body.length);
        try (OutputStream os = c.getOutputStream()) {
            os.write(body);
        }
        int code = c.getResponseCode();
        if (code != 200) {
            String err = "";
            try (InputStream es = c.getErrorStream()) {
                if (es != null) {
                    byte[] eb = readAll(es);
                    err = new String(eb, StandardCharsets.UTF_8);
                    if (err.length() > 160) err = err.substring(0, 160);
                }
            } catch (IOException ignored) {
            }
            c.disconnect();
            throw new IOException("Lens HTTP " + code + " " + err.replace('\n', ' '));
        }
        byte[] resp;
        try (InputStream is = c.getInputStream()) {
            resp = readAll(is);
        } finally {
            c.disconnect();
        }
        return parseResponse(resp);
    }

    private static byte[] readAll(InputStream is) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
        return bo.toByteArray();
    }

    // ---------- test helper: builds a fake server response ----------
    static byte[] fakeResponse(String[][] lines) {
        ByteArrayOutputStream para = new ByteArrayOutputStream();
        for (String[] words : lines) {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            for (int i = 0; i < words.length; i++) {
                ByteArrayOutputStream w = new ByteArrayOutputStream();
                stringField(w, 2, words[i]);
                if (i < words.length - 1) stringField(w, 3, " ");
                bytesField(line, 1, w.toByteArray());
            }
            bytesField(para, 2, line.toByteArray());
        }
        ByteArrayOutputStream layout = new ByteArrayOutputStream();
        bytesField(layout, 1, para.toByteArray());
        ByteArrayOutputStream text = new ByteArrayOutputStream();
        bytesField(text, 1, layout.toByteArray());
        stringField(text, 2, "fa");
        ByteArrayOutputStream objects = new ByteArrayOutputStream();
        bytesField(objects, 3, text.toByteArray());
        ByteArrayOutputStream resp = new ByteArrayOutputStream();
        bytesField(resp, 2, objects.toByteArray());
        return resp.toByteArray();
    }
}
