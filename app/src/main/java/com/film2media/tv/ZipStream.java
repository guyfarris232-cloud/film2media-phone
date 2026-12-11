package com.film2media.tv;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * Minimal streaming ZIP writer. Entries are written with deflate level 0 (stored blocks,
 * no size increase for video) plus a data descriptor, so nothing has to be buffered or
 * seekable. Writes classic ZIP when everything fits in 32 bits, Zip64 otherwise.
 */
public final class ZipStream {

    private static final long MAGIC32 = 0xFFFFFFFFL;

    private static final class Entry {
        byte[] name;
        long offset;
        long crc;
        long csize;
        long size;
        int dosTime;
        int dosDate;
    }

    private final OutputStream out;
    private final boolean forceZip64;
    private final List<Entry> entries = new ArrayList<>();
    private final Deflater deflater = new Deflater(Deflater.NO_COMPRESSION, true);
    private final CRC32 crc = new CRC32();
    private final byte[] buf = new byte[64 * 1024];
    private long pos = 0;
    private Entry cur;
    private boolean finished = false;

    public ZipStream(OutputStream out) {
        this(out, false);
    }

    public ZipStream(OutputStream out, boolean forceZip64) {
        this.out = out;
        this.forceZip64 = forceZip64;
    }

    private static void le16(byte[] b, int o, int v) {
        b[o] = (byte) v;
        b[o + 1] = (byte) (v >>> 8);
    }

    private static void le32(byte[] b, int o, long v) {
        b[o] = (byte) v;
        b[o + 1] = (byte) (v >>> 8);
        b[o + 2] = (byte) (v >>> 16);
        b[o + 3] = (byte) (v >>> 24);
    }

    private static void le64(byte[] b, int o, long v) {
        le32(b, o, v & 0xFFFFFFFFL);
        le32(b, o + 4, (v >>> 32) & 0xFFFFFFFFL);
    }

    private void raw(byte[] b, int off, int len) throws IOException {
        out.write(b, off, len);
        pos += len;
    }

    public long bytesWritten() {
        return pos;
    }

    public void beginEntry(String name) throws IOException {
        if (cur != null) throw new IllegalStateException("entry open");
        Entry e = new Entry();
        e.name = name.getBytes(StandardCharsets.UTF_8);
        e.offset = pos;
        java.util.Calendar c = java.util.Calendar.getInstance();
        int year = Math.max(1980, c.get(java.util.Calendar.YEAR));
        e.dosTime = (c.get(java.util.Calendar.HOUR_OF_DAY) << 11) | (c.get(java.util.Calendar.MINUTE) << 5)
                | (c.get(java.util.Calendar.SECOND) / 2);
        e.dosDate = ((year - 1980) << 9) | ((c.get(java.util.Calendar.MONTH) + 1) << 5) | c.get(java.util.Calendar.DAY_OF_MONTH);
        // local file header, sizes/crc come in the data descriptor
        byte[] h = new byte[30 + e.name.length];
        le32(h, 0, 0x04034b50L);
        le16(h, 4, forceZip64 ? 45 : 20);
        le16(h, 6, 0x0808);          // bit 3 = data descriptor, bit 11 = UTF-8 names
        le16(h, 8, 8);               // deflate
        le16(h, 10, e.dosTime);
        le16(h, 12, e.dosDate);
        le32(h, 14, 0);
        le32(h, 18, 0);
        le32(h, 22, 0);
        le16(h, 26, e.name.length);
        le16(h, 28, 0);
        System.arraycopy(e.name, 0, h, 30, e.name.length);
        raw(h, 0, h.length);
        crc.reset();
        deflater.reset();
        cur = e;
    }

    public void write(byte[] b, int off, int len) throws IOException {
        if (cur == null) throw new IllegalStateException("no entry");
        if (len <= 0) return;
        crc.update(b, off, len);
        cur.size += len;
        deflater.setInput(b, off, len);
        while (!deflater.needsInput()) {
            int n = deflater.deflate(buf);
            if (n > 0) {
                cur.csize += n;
                raw(buf, 0, n);
            }
        }
    }

    public void endEntry() throws IOException {
        if (cur == null) throw new IllegalStateException("no entry");
        deflater.finish();
        while (!deflater.finished()) {
            int n = deflater.deflate(buf);
            if (n > 0) {
                cur.csize += n;
                raw(buf, 0, n);
            }
        }
        cur.crc = crc.getValue();
        boolean big = forceZip64 || cur.csize >= MAGIC32 || cur.size >= MAGIC32;
        byte[] d = new byte[big ? 24 : 16];
        le32(d, 0, 0x08074b50L);
        le32(d, 4, cur.crc);
        if (big) {
            le64(d, 8, cur.csize);
            le64(d, 16, cur.size);
        } else {
            le32(d, 8, cur.csize);
            le32(d, 12, cur.size);
        }
        raw(d, 0, d.length);
        entries.add(cur);
        cur = null;
    }

    public void finish() throws IOException {
        if (finished) return;
        if (cur != null) endEntry();
        long cdStart = pos;
        boolean anyZip64 = forceZip64;
        for (Entry e : entries) {
            boolean zs = e.size >= MAGIC32 || e.csize >= MAGIC32;
            boolean zo = e.offset >= MAGIC32;
            boolean z = forceZip64 || zs || zo;
            int extraLen = 0;
            if (z) extraLen = 4 + (zs || forceZip64 ? 16 : 0) + (zo || forceZip64 ? 8 : 0);
            byte[] h = new byte[46 + e.name.length + extraLen];
            le32(h, 0, 0x02014b50L);
            le16(h, 4, z ? 45 : 20);
            le16(h, 6, z ? 45 : 20);
            le16(h, 8, 0x0808);
            le16(h, 10, 8);
            le16(h, 12, e.dosTime);
            le16(h, 14, e.dosDate);
            le32(h, 16, e.crc);
            boolean useS = zs || forceZip64;
            boolean useO = zo || forceZip64;
            le32(h, 20, useS ? MAGIC32 : e.csize);
            le32(h, 24, useS ? MAGIC32 : e.size);
            le16(h, 28, e.name.length);
            le16(h, 30, extraLen);
            le16(h, 32, 0);
            le16(h, 34, 0);
            le16(h, 36, 0);
            le32(h, 38, 0);
            le32(h, 42, useO ? MAGIC32 : e.offset);
            System.arraycopy(e.name, 0, h, 46, e.name.length);
            int p = 46 + e.name.length;
            if (z) {
                anyZip64 = true;
                le16(h, p, 0x0001);
                le16(h, p + 2, extraLen - 4);
                p += 4;
                if (useS) {
                    le64(h, p, e.size);
                    le64(h, p + 8, e.csize);
                    p += 16;
                }
                if (useO) {
                    le64(h, p, e.offset);
                    p += 8;
                }
            }
            raw(h, 0, h.length);
        }
        long cdSize = pos - cdStart;
        int n = entries.size();
        boolean z64 = anyZip64 || n >= 0xFFFF || cdStart >= MAGIC32 || cdSize >= MAGIC32;
        if (z64) {
            long z64Pos = pos;
            byte[] r = new byte[56];
            le32(r, 0, 0x06064b50L);
            le64(r, 4, 44);
            le16(r, 12, 45);
            le16(r, 14, 45);
            le32(r, 16, 0);
            le32(r, 20, 0);
            le64(r, 24, n);
            le64(r, 32, n);
            le64(r, 40, cdSize);
            le64(r, 48, cdStart);
            raw(r, 0, r.length);
            byte[] l = new byte[20];
            le32(l, 0, 0x07064b50L);
            le32(l, 4, 0);
            le64(l, 8, z64Pos);
            le32(l, 16, 1);
            raw(l, 0, l.length);
        }
        byte[] e = new byte[22];
        le32(e, 0, 0x06054b50L);
        le16(e, 4, 0);
        le16(e, 6, 0);
        le16(e, 8, z64 ? 0xFFFF : n);
        le16(e, 10, z64 ? 0xFFFF : n);
        le32(e, 12, z64 ? MAGIC32 : cdSize);
        le32(e, 16, z64 ? MAGIC32 : cdStart);
        le16(e, 20, 0);
        raw(e, 0, e.length);
        out.flush();
        deflater.end();
        finished = true;
    }
}
