package com.github.catvod.crawler;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.zip.ZipFile;

import com.github.tvbox.osc.util.MD5;

/** Validate a completed module before replacing a working cache. MD5 is legacy feed metadata,
 * not proof of authorship. Only load code from sources the owner trusts. */
public final class ModuleCache {
    private ModuleCache() {}
    private static final int MAX_BYTES = 64 * 1024 * 1024;

    public static void copy(InputStream input, OutputStream output) throws IOException {
        byte[] buffer = new byte[16384];
        int n, bytes = 0;
        while ((n = input.read(buffer)) != -1) {
            if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
            bytes += n;
            if (bytes > MAX_BYTES) throw new IOException("Module size limit");
            output.write(buffer, 0, n);
        }
    }

    public static File commit(File temp, File dest, String expected) throws IOException {
        if (temp.length() <= 0 || temp.length() > MAX_BYTES) throw new IOException("Invalid module length");
        if (expected != null && !expected.isEmpty() && !MD5.getFileMd5(temp).equalsIgnoreCase(expected))
            throw new IOException("Module checksum mismatch");
        try (ZipFile archive = new ZipFile(temp)) {
            if (archive.getEntry("classes.dex") == null) throw new IOException("Missing module code");
        }
        if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
        Files.move(temp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        return dest;
    }
}
