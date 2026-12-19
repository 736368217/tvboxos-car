package com.github.tvbox.osc.server;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** The remote file tool must never alias the root or truncate an existing file on failed input. */
final class LanFiles {
    private LanFiles() {}
    static final long MAX_UPLOAD = 64L * 1024 * 1024;
    private static final long MAX_EXPANDED = 128L * 1024 * 1024;

    static File resolve(File rootDir, String relative, boolean allowRoot) throws IOException {
        if (rootDir == null || relative == null) return null;
        File root = rootDir.getCanonicalFile();
        String name = relative.trim().replace('\\', '/');
        if (name.indexOf('\0') >= 0) return null;
        File file = root;
        for (String part : name.split("/")) {
            if (part.isEmpty() || part.equals(".")) continue;
            if (part.equals("..") || part.equalsIgnoreCase("tvbox_backup")
                    || part.regionMatches(true, 0, "TVBox-Diag-", 0, 11)) return null;
            file = new File(file, part);
            if (Files.isSymbolicLink(file.toPath())) return null;
        }
        if (file.equals(root)) return allowRoot ? root : null;
        return file.getCanonicalPath().startsWith(root.getPath() + File.separator) ? file : null;
    }

    static long write(InputStream input, File target, long budget) throws IOException {
        File parent = target.getParentFile();
        if (parent == null || target.isDirectory() || (!parent.mkdirs() && !parent.isDirectory()))
            throw new IOException("Invalid output directory");
        File temp = File.createTempFile(".upload-", ".part", parent);
        long count = 0;
        try {
            try (OutputStream out = Files.newOutputStream(temp.toPath())) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = input.read(buf)) != -1) {
                    count += n;
                    if (count > budget) throw new IOException("File exceeds transfer limit");
                    out.write(buf, 0, n);
                }
            }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return count;
        } finally {
            Files.deleteIfExists(temp.toPath());
        }
    }

    static void unzip(File archive, File directory) throws IOException {
        try (ZipFile zip = new ZipFile(archive)) {
            if (zip.size() > 1024) throw new IOException("Too many archive entries");
            // Validate the complete directory before writing even the first entry.
            long remaining = MAX_EXPANDED;
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (name.startsWith("/") || name.startsWith("\\") || resolve(directory, name, false) == null
                        || entry.getSize() < 0 || entry.getSize() > remaining) throw new IOException("Invalid archive entry");
                remaining -= entry.getSize();
            }
            entries = zip.entries();
            remaining = MAX_EXPANDED;
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                File target = resolve(directory, entry.getName(), false);
                if (target == null) throw new IOException("Invalid archive destination");
                if (entry.isDirectory()) {
                    if (!target.exists() && target.mkdirs()) new File(target, ".tvbox_folder").createNewFile();
                    if (!target.isDirectory()) throw new IOException("Invalid folder");
                } else {
                    try (InputStream input = zip.getInputStream(entry)) {
                        remaining -= write(input, target, remaining);
                    }
                }
            }
        }
    }
}
