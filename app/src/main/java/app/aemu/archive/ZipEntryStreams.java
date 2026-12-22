package app.aemu.archive;

import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;

import java.io.IOException;
import java.io.InputStream;
import java.util.zip.ZipEntry;

/**
 * The data of a zip entry. Commons Compress finds the entries; the bytes of a DEFLATED one are inflated by libaemuarc (zlib) instead of
 * its Java chain (an InflaterInputStream that pulls 512 bytes at a time through three wrapper streams: a multi-GB firmware tar inflated
 * that way is a fraction of what the phone can do). The compressed bytes are read in 256 KB blocks straight from the archive.
 * Stored entries, other methods (Deflate64, BZip2 ...), encrypted entries and a JVM without the library go through [ZipFile.getInputStream].
 * Closing the result closes the entry stream.
 */
public final class ZipEntryStreams {
    private ZipEntryStreams() {}

    public static InputStream open(ZipFile zip, ZipArchiveEntry e) throws IOException {
        if (NativeArc.AVAILABLE && e.getMethod() == ZipEntry.DEFLATED && e.getSize() != 0
                && !e.getGeneralPurposeBit().usesEncryption() && zip.canReadEntryData(e)) {
            InputStream raw = zip.getRawInputStream(e);
            if (raw != null) {
                try {
                    long packed = e.getCompressedSize();
                    int cap = packed >= 0 && packed < (1 << 18) ? (int) packed + 64 : 1 << 18; // small entries: a small buffer
                    return new NativeInputStream(NativeArc.DEFLATE, raw, cap);
                } catch (UnsatisfiedLinkError | IOException ex) {
                    raw.close(); // fall through to the Java reader
                }
            }
        }
        return zip.getInputStream(e);
    }
}
