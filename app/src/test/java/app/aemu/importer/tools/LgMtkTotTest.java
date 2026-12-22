/* Added for AEmulator Plus, 2026-12-21: tests for the MediaTek LG TOT/BIN import (LG L20 D100, MT6572). GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.importer.tools;

import static org.junit.Assert.*;

import app.aemu.importer.tools.FirmwareToolset.Artifact;
import app.aemu.importer.tools.FirmwareToolset.Role;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * LG's MediaTek packages (the .bin inside the KDZ of an LG L20 / D100, "LGUP_MT6572.dll") use the 0xAA55DD44 TOT container, but
 * their chunks are not named by an indexed name table: a table of "SISI" records at 0x80000 lists the partitions with MediaTek's
 * names (ANDROID, BOOTIMG, RECOVERY ...) and their eMMC addresses, and every chunk carries an eMMC address. Before the fix every
 * chunk came out as part_N.img and the import ended with "no system/boot/recovery found". The package is built here from
 * scratch (no firmware is shipped with the tests).
 */
public class LgMtkTotTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final int SECTOR = 512;
    private static final long DATA_START = 0x100000L;

    private static void le32(byte[] b, int o, long v) {
        b[o] = (byte) v; b[o + 1] = (byte) (v >> 8); b[o + 2] = (byte) (v >> 16); b[o + 3] = (byte) (v >> 24);
    }

    private static void le64(byte[] b, int o, long v) { le32(b, o, v); le32(b, o + 4, v >>> 32); }

    private static void put(byte[] b, int o, String s) {
        byte[] x = s.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(x, 0, b, o, x.length);
    }

    private static byte[] header() {
        byte[] h = new byte[0x60];
        put(h, 0, "SISI"); le32(h, 4, 1); le32(h, 8, 0x60); put(h, 0xc, "SI_FILE_INFO"); put(h, 0x38, "MT6572"); put(h, 0x48, "EMMC");
        return h;
    }

    private static byte[] record(String file, String part, long start, long size) {
        byte[] r = new byte[0x140];
        put(r, 0, "SISI"); le32(r, 4, 2); le32(r, 8, 0x140);
        put(r, 0x10, file); put(r, 0x100, part);
        le64(r, 0x120, start); le64(r, 0x128, size);
        return r;
    }

    private static void chunk(RandomAccessFile w, int idx, long diskBytes, long fileSector, long sectors, byte[] first) throws Exception {
        byte[] e = new byte[16];
        le32(e, 0, diskBytes / SECTOR); le32(e, 4, fileSector); le32(e, 8, sectors);
        w.seek(0x2010 + 16L * idx); w.write(e);
        byte[] data = new byte[(int) (sectors * SECTOR)];
        Arrays.fill(data, (byte) (0x40 + idx));
        System.arraycopy(first, 0, data, 0, first.length);
        w.seek(DATA_START + fileSector * SECTOR); w.write(data);
    }

    /** Partitions (bytes): PRELOADER 0..0x2000, BOOTIMG 0x2000..0x6000, RECOVERY 0x6000..0xa000, MISC fixed at 0x20000, ANDROID right after it. */
    private File build() throws Exception {
        File f = tmp.newFile("lgmtk.bin");
        try (RandomAccessFile w = new RandomAccessFile(f, "rw")) {
            w.setLength(DATA_START + 64L * SECTOR);
            byte[] top = new byte[8]; le32(top, 0, 0xAA55DD44L); le32(top, 4, 0x4D54504BL); w.seek(0); w.write(top);
            byte[] ap = new byte[4]; le32(ap, 0, 0xAA55EC33L); w.seek(0x2000); w.write(ap);
            // chunk entries, closed by an entry that starts with 0xffffffff
            byte[] end = new byte[16]; Arrays.fill(end, (byte) 0xff); w.seek(0x2010 + 16L * 6); w.write(end);
            // SISI table
            w.seek(0x80000);
            w.write(header());
            w.write(record("preloader.bin", "PRELOADER", 0, 0x2000));
            w.write(record("boot.img", "BOOTIMG", 0, 0x4000));
            w.write(record("recovery.img", "RECOVERY", 0, 0x4000));
            w.write(record("NONE", "MISC", 0x20000, 0x1000));
            w.write(record("system.img", "ANDROID", 0, 0x10000));
            // chunks: preloader, boot, recovery, two pieces of system with a gap between them
            chunk(w, 0, 0x0, 0, 4, "PRE0".getBytes(StandardCharsets.US_ASCII));
            chunk(w, 1, 0x2000, 4, 8, "ANDROID!".getBytes(StandardCharsets.US_ASCII));
            chunk(w, 2, 0x6000, 12, 8, "ANDROID!".getBytes(StandardCharsets.US_ASCII));
            chunk(w, 3, 0x21000, 20, 8, "SYS0".getBytes(StandardCharsets.US_ASCII));
            chunk(w, 4, 0x21000 + 0x8000, 28, 8, "SYS1".getBytes(StandardCharsets.US_ASCII));
            chunk(w, 5, 0x20000, 36, 2, "MISC".getBytes(StandardCharsets.US_ASCII));
        }
        return f;
    }

    private static Artifact find(List<Artifact> l, Role r) {
        for (Artifact a : l) if (a.role == r) return a;
        return null;
    }

    private static byte[] read(File f, long at, int n) throws Exception {
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) { byte[] b = new byte[n]; r.seek(at); r.readFully(b); return b; }
    }

    @Test public void tableIsParsedWithFixedAndFollowingStarts() throws Exception {
        try (RandomAccessFile r = new RandomAccessFile(build(), "r")) {
            List<FirmwareToolset.Lg.Part> p = FirmwareToolset.Lg.readSisi(r);
            assertEquals(5, p.size());
            assertEquals(0x2000L, p.get(1).start);      // BOOTIMG follows PRELOADER
            assertEquals(0x6000L, p.get(2).start);      // RECOVERY follows BOOTIMG
            assertEquals(0x20000L, p.get(3).start);     // MISC: fixed address
            assertEquals(0x21000L, p.get(4).start);     // ANDROID follows MISC, not RECOVERY
            assertEquals(0x10000L, p.get(4).size);
        }
    }

    @Test public void mediaTekNamesBecomeSystemBootRecovery() {
        assertEquals("system", FirmwareToolset.Lg.mtkName("ANDROID"));
        assertEquals("boot", FirmwareToolset.Lg.mtkName("BOOTIMG"));
        assertEquals("recovery", FirmwareToolset.Lg.mtkName("RECOVERY"));
        assertEquals("cust", FirmwareToolset.Lg.mtkName("CUST"));
    }

    @Test public void extractsSystemBootAndRecovery() throws Exception {
        List<String> log = new ArrayList<>();
        List<Artifact> out = FirmwareToolset.Lg.extractTot(build(), tmp.newFolder("work"), log::add);

        Artifact sys = find(out, Role.SYSTEM), boot = find(out, Role.BOOT), rec = find(out, Role.RECOVERY);
        assertNotNull("system", sys); assertNotNull("boot", boot); assertNotNull("recovery", rec);

        assertEquals(0x4000L, boot.file.length());
        assertArrayEquals("ANDROID!".getBytes(StandardCharsets.US_ASCII), read(boot.file, 0, 8));
        assertEquals(0x4000L, rec.file.length());
        assertArrayEquals("ANDROID!".getBytes(StandardCharsets.US_ASCII), read(rec.file, 0, 8));
        assertEquals((byte) 0x42, read(rec.file, 0x100, 1)[0]);                       // the recovery's own chunk, not the boot's

        // the image is as big as the partition (an ext4 counting more blocks than the file holds is not mounted), chunks sit at their address
        assertEquals(0x10000L, sys.file.length());
        assertArrayEquals("SYS0".getBytes(StandardCharsets.US_ASCII), read(sys.file, 0, 4));
        assertArrayEquals("SYS1".getBytes(StandardCharsets.US_ASCII), read(sys.file, 0x8000, 4));
        assertEquals((byte) 0, read(sys.file, 0x4000, 1)[0]);                         // the gap stays zero
        assertEquals((byte) 0, read(sys.file, 0xF000, 1)[0]);                         // so does the tail the chunks do not reach
    }

    @Test public void partitionsNobodyConsumesAreNotExtracted() throws Exception {
        List<Artifact> out = FirmwareToolset.Lg.extractTot(build(), tmp.newFolder("work2"), s -> { });
        for (Artifact a : out) assertTrue(a.file.getName(), Arrays.asList("system.img", "boot.img", "recovery.img").contains(a.file.getName()));
    }

    /** A TOT of the old kind (name table, no SISI table) must be left to the code that was there before. */
    @Test public void packageWithoutSisiTableIsNotTouched() throws Exception {
        File f = tmp.newFile("plain.bin");
        try (RandomAccessFile w = new RandomAccessFile(f, "rw")) {
            w.setLength(DATA_START + 4096);
            try (RandomAccessFile r = new RandomAccessFile(f, "r")) { assertTrue(FirmwareToolset.Lg.readSisi(r).isEmpty()); }
        }
    }
}
